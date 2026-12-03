# Evidence C07-B — worker, inbox và recovery

Ngày chạy local: 02/12/2026 (Asia/Saigon). Base `1ef1afd`. MySQL Testcontainers `mysql:8.4`, Java 21, Gradle 9.8.1. Candidate head và GitHub CI sẽ được ghi trong PR body để tránh commit-SHA vòng lặp.

## QA05 — outage 5 phút

Campaign dùng 200 account và 100 thao tác/giây trong 300 giây: mỗi giây 50 wallet reads và 50 payment theo tỷ lệ 16 TOPUP / 25 TRANSFER / 9 WITHDRAW. Worker disabled trong toàn bộ pha tải. Đây là campaign recovery riêng; không chạy lại baseline C00-B 32 phút.

| Thuộc tính | Kết quả thực tế |
|---|---:|
| Outage | 300.023 s |
| Tổng thao tác | 30.000 |
| Wallet read thành công | 15.000 |
| Payment thành công / lỗi | 15.000 / 0 |
| Backlog PENDING | 15.000 |
| Recovery configuration | 4 worker loops, batch 50, lease 30 s, jitter 0 trong test |
| Drain time | 77.699 s |
| Outbox cuối | 15.000 DONE, 0 DEAD |
| Notification | 22.500; transfer sinh hai recipient |
| Duplicate `(event,recipient,channel)` | 0 |

Lệnh: `./gradlew test --tests "*C07OutageRecoveryAcceptanceTest" --no-daemon` → **PASS**, 7m01s.

Capacity limitation được giữ minh bạch: lần chạy đầu với 2 recovery loops xử lý hết 15.000 event nhưng mất xấp xỉ 226 giây, vượt mục tiêu 120 giây và test FAIL. Không giảm tải; lần PASS tăng recovery concurrency lên 4 và tắt riêng INFO log per-event trong test để phép đo không bị chi phối bởi 15.000 dòng console. Production vẫn giữ structured outcome logs.

## QA06 và regression

- `TwoApplicationWorkerIntegrationTest`: hai Spring application context thật dùng chung MySQL, claim không trùng, đóng instance A giữa backlog, instance B drain đủ 120 event; 120 notification, 0 duplicate; tổng counter DONE = 120; health UP. PASS.
- `OutboxWorkerInboxIntegrationTest`: 8 case PASS gồm payment/inbox, claim race/CAS, crash/lease/fencing, transaction rollback, retry/DEAD/replay concurrent, HTTP ownership/cursor, dispatch EXPLAIN và reservation/activation retry-budget regression.
- `DatabaseMigrationIntegrationTest`: V3 có dữ liệu nâng V4 không đổi business/outbox, migration lặp không phát sinh thay đổi. PASS trong focused run.
- `ModuleArchitectureTest`: notification chỉ phụ thuộc public platform API. PASS trong focused run.

Full backend suite được ghi dưới đây; GitHub required CI được cập nhật trên PR sau push. Không có benchmark C00-B, raw CSV hay worktree khác bị sửa.

## Full backend regression

`./gradlew test --no-daemon` → **PASS** trong 13m55s: 349 tests, 0 failures, 0 errors, 0 skipped. QA05 trong full suite chạy lại nguyên vẹn: outage 300.018 s, backlog 15.000, drain 83.723 s, 15.000 DONE, 22.500 notification và 0 duplicate.

CI push run `46857027544` trên Linux phát hiện test pacing đặt request cuối ở 299.990 s: runner nhanh đo outage `4m59.997918231s`, thiếu 2,082 ms và fail đúng assertion 5 phút. Windows chậm hơn vô tình vượt mốc nên không tái hiện. Fix giữ worker disabled đến deadline monotonic `start + 300s` sau khi load tasks hoàn tất; không tăng timeout, giảm tải hoặc nới SLA.

Sau fix, worker loops không còn tự chạy `COUNT(*)` sau mỗi batch; coordinator kiểm tra trạng thái tập trung mỗi 100 ms, giống production scheduler hơn và loại tải đo nhân tạo. Targeted QA05 PASS với drain 81.924 s. Full suite cuối PASS trong 15m05s: 349 tests, 0 failures/errors/skips; outage 300.033 s, drain 101.165 s, 15.000 DONE, 0 DEAD và 0 duplicate.

## P2 — unprocessed batch tail và retry budget

Trên implementation reviewed `f520413`, regression MySQL 8.4 tái hiện: batch 2, lease 100 ms, handler đầu giữ 150 ms. Tail handler được gọi 0 lần nhưng `attempts=1`; test FAIL. Root cause là batch claim đồng thời tăng attempts và bắt đầu lease cho mọi row trước khi xử lý tuần tự.

Fix tách reserve và activate. Reserve giữ token/lease nhưng không tăng attempts. Ngay trước handler, activation bằng token hiện hành commit `attempts+1` và gia hạn lease. Sáu lần tail reservation hết lease/reclaim trước activation giữ `attempts=0`, status không DEAD và handler 0 call. Sau đó handler thật được gọi 5 lần: bốn failure tiêu hao attempts 1–4, lần 5 success, row DONE và đúng một inbox. Test crash sau handler start chứng minh attempt 1 được giữ; token mới reclaim, stale token không complete; activation kế tiếp là attempt 2 và thành công.

Durable activation có chi phí throughput đo được. Bản đầu gồm UPDATE + SELECT chỉ hoàn tất 8.800/15.000 event trong 120 giây với 4 workers. CAS tối ưu bỏ SELECT đạt 13.600/15.000 với 4 workers. Năm workers hoàn tất toàn bộ nhưng drain đo 120,075 ms nên vẫn FAIL strict gate. Sáu workers PASS: outage 300,033 ms, backlog 15.000, drain 94,743 ms, 15.000 DONE, 0 DEAD, 22.500 notification và 0 duplicate. Workload, lease, batch và SLA không thay đổi.

Full backend suite trên diff P2 cuối: `./gradlew test --no-daemon` → **PASS** trong 15m47s: 351 tests, 0 failures, 0 errors, 0 skipped. QA05 trong full suite: outage 300,053 ms, 30.000 operations, 15.000 payment thành công/0 lỗi, backlog 15.000, 6 recovery workers, drain 101,627 ms, 15.000 DONE, 0 DEAD, 22.500 notification và 0 duplicate.

## CI Linux — transient claim deadlock

PR run `46948564051` trên head `7173d5c` chạy đủ 351 tests nhưng QA05 FAIL tại `Future.get`: một trong sáu drainer gặp MySQL error 1213, `Deadlock found when trying to get lock`, trong transaction `JdbcOutboxWorkerStore.claim()`. Transaction rollback trước activation nên không có attempt hoặc reservation dở dang được commit. Production scheduler đã bắt `DataAccessException` tại safe-poll boundary và tiếp tục vòng sau; QA05 gọi trực tiếp raw `pollOnce()`, vì vậy timing Linux làm exception transient thoát khỏi future trong khi local Windows không gặp deadlock ở lần chạy trước.

Fix cho recovery harness đi qua cùng safe-poll boundary với production và thêm `OutboxWorkerSafePollingTest`: poll đầu nhận `CannotAcquireLockException`, poll kế tiếp vẫn chạy thành công; observer ghi đúng một DB failure và một poll success. Không đổi claim SQL, lease, batch, attempts, workload hay SLA.

Targeted MySQL 8.4 sau fix ngày 03/12/2026: QA05 **PASS** trong 7m37s, outage 300,021 ms, backlog 15.000, sáu recovery workers, drain 97,331 ms, 15.000 DONE, 0 DEAD, 22.500 notification, 0 duplicate. Nhóm worker/inbox + QA06 + safe-poll **PASS** 10/10 tests: `OutboxWorkerInboxIntegrationTest` 8, `TwoApplicationWorkerIntegrationTest` 1, `OutboxWorkerSafePollingTest` 1; 0 failures/errors/skips.

Full backend regression sau fix: `./gradlew test --no-daemon --rerun-tasks` → **PASS** trong 14m06s: 352 tests, 0 failures, 0 errors, 0 skipped. QA05 trong full suite: outage 300,018 ms, backlog 15.000, drain 97,512 ms, 15.000 DONE, 0 DEAD, 22.500 notification và 0 duplicate.

## P2 — production scheduler acceptance

Evidence continuous-poll ở trên không còn được dùng để chứng minh QA05 SLA. QA05 mới khởi động đúng một production `OutboxWorker` qua lifecycle `start()`, bên trong dùng `scheduleWithFixedDelay` concurrency 8. Coordinator chỉ đọc status mỗi 100 ms. Cấu hình cuối lấy từ application properties: batch 100, active delay 50 ms, idle DB poll 1 giây, lease 30 giây, pool tối đa 10.

Final production-component run trên MySQL 8.4.13/Java 21/Windows 11: outage 300.029 giây; 15.000/15.000 Payment thành công, p95 59 ms, max 378 ms; backlog 15.000; recovery 94.009 giây; throughput 159,56 event/s; 15.000 DONE, 0 PENDING/CLAIMED/DEAD, 22.500 notification, 0 duplicate; Hikari peak 8/10. Hai stability runs của cùng scheduler topology trước khi gom thành một component đạt 79.547 và 104.864 giây. Không có `outbox_poll_failed`.

Testcontainers không cung cấp DB CPU telemetry đáng tin cậy, nên evidence không bịa CPU. Resource evidence khả dụng là Hikari peak-active, Payment latency/failure, MySQL deadlock logs và wall-clock throughput. Chi tiết tất cả candidate PASS/FAIL nằm trong `c07-b-qa05-production-scheduler.md`.

Targeted correctness/regression sau scheduler fix: 30/30 PASS, gồm worker/inbox 8, QA06 1, safe/idle scheduler 2, migration 12, observability 5 và architecture 2. Full backend `./gradlew test --no-daemon --rerun-tasks` → **PASS** trong 14m10s: 353 tests, 0 failures, 0 errors, 0 skipped. QA05 trong full suite: outage 300,013 ms, drain 78,914 ms, throughput 190,08 event/s, 15.000 DONE, 0 PENDING/CLAIMED/DEAD, 0 duplicate; Payment p95 33 ms, max 405 ms; Hikari peak 8/10.
