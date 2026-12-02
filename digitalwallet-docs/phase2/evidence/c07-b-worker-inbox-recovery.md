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
- `OutboxWorkerInboxIntegrationTest`: 6 case PASS gồm payment/inbox, claim race/CAS, crash/lease/fencing, transaction rollback, retry/DEAD/replay concurrent, HTTP ownership/cursor và dispatch EXPLAIN.
- `DatabaseMigrationIntegrationTest`: V3 có dữ liệu nâng V4 không đổi business/outbox, migration lặp không phát sinh thay đổi. PASS trong focused run.
- `ModuleArchitectureTest`: notification chỉ phụ thuộc public platform API. PASS trong focused run.

Full backend suite được ghi dưới đây; GitHub required CI được cập nhật trên PR sau push. Không có benchmark C00-B, raw CSV hay worktree khác bị sửa.

## Full backend regression

`./gradlew test --no-daemon` → **PASS** trong 13m55s: 349 tests, 0 failures, 0 errors, 0 skipped. QA05 trong full suite chạy lại nguyên vẹn: outage 300.018 s, backlog 15.000, drain 83.723 s, 15.000 DONE, 22.500 notification và 0 duplicate.

CI push run `46857027544` trên Linux phát hiện test pacing đặt request cuối ở 299.990 s: runner nhanh đo outage `4m59.997918231s`, thiếu 2,082 ms và fail đúng assertion 5 phút. Windows chậm hơn vô tình vượt mốc nên không tái hiện. Fix giữ worker disabled đến deadline monotonic `start + 300s` sau khi load tasks hoàn tất; không tăng timeout, giảm tải hoặc nới SLA.

Sau fix, worker loops không còn tự chạy `COUNT(*)` sau mỗi batch; coordinator kiểm tra trạng thái tập trung mỗi 100 ms, giống production scheduler hơn và loại tải đo nhân tạo. Targeted QA05 PASS với drain 81.924 s. Full suite cuối PASS trong 15m05s: 349 tests, 0 failures/errors/skips; outage 300.033 s, drain 101.165 s, 15.000 DONE, 0 DEAD và 0 duplicate.
