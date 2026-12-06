# C11-B — Final benchmark r1

Ngày chạy: 06/12/2026 (Asia/Saigon). Source được đo là
`038791a3ca3718c1014242114b71f0e1e037d95b`, integration base
`d715aaca10f7b255a83335e36714fcbb5696f590`. Contract vẫn **PROPOSED / IN
PROGRESS — NOT ACCEPTED**.

## Cấu hình và tính toàn vẹn

Ba standard run và một hot-wallet run đều dùng MySQL 8.4.13, k6 image đã khóa digest, 200
accounts, target 100 request/s, ramp 120 giây và tổng thời gian 1.920 giây. Production C07 worker
được bật với concurrency 8, batch 100, delay active 50 ms/idle 1 giây, lease 30 giây và tối đa năm
attempt. Pool ứng dụng giữ 10 connection. Mỗi run tạo DB volume sạch và xác minh image ID, OCI
revision và source fingerprint trước workload.

Máy đo là Windows NT 10.0.26300.0, Core i5-12450HX/12 logical CPU, RAM host
12.578.578.432 byte. Docker Desktop chỉ được cấp 6.059.343.872 byte; SUT, MySQL và k6 là ba
container riêng nhưng dùng chung host. Đây là giới hạn so sánh, không phải capacity result trên host
cô lập.

## Standard campaign

| Run | HTTP | RPS | p50 ms | p95 ms | p99 ms | Unexpected | Mandatory |
|---|---:|---:|---:|---:|---:|---:|---|
| load-run-01 | 180.889 | 93,612 | 14,917 | 499,258 | 3.748,888 | 1 transfer 409 | PASS |
| load-run-02 | 175.369 | 90,741 | 15,250 | 1.843,125 | 5.360,183 | 1 withdraw 409 | PASS |
| load-run-03 | 104.969 | 39,206 | 27,644 | 3.181,130 | 6.208,181 | 0 | PASS |
| **median** | — | **90,741** | **15,250** | **1.843,125** | **5.360,183** | **1** | — |

Variation rất lớn: coefficient of variation RPS 33,55%, p95 59,47%. Run 03 xấu vẫn được giữ và
tham gia median. Một attempt run 03 trước đó bị runtime orchestration thay thế giữa chừng được giữ ở
`load-run-03-interrupted-runtime/`, đánh dấu `INVALID_INTERRUPTED` và không tham gia aggregate; raw
không bị xóa hay ghi đè.

Mọi official run có k6 exit 0, raw/counter nhất quán, đủ wallet, zero ledger mismatch/negative
balance/client invariant, đúng một outbox event cho mỗi transaction, zero missing/orphan/DEAD,
PENDING/CLAIMED cuối run bằng 0, zero duplicate inbox và C10 COMPLETED không finding.

## QA08 so với C00-B

| Metric | C00 median | Phase 2 median | Thay đổi | Budget | Kết quả |
|---|---:|---:|---:|---|---|
| Achieved RPS | 92,552 | 90,741 | -1,957% | không giảm quá 10% | PASS |
| p50 | 8,503 ms | 15,250 ms | +79,339% | chỉ báo cáo | — |
| p95 | 357,556 ms | 1.843,125 ms | **+415,478%** | không tăng quá 10% | **FAIL** |
| p99 | 4.441,377 ms | 5.360,183 ms | +20,687% | chỉ báo cáo | — |

**QA08 FAIL** vì p95 vượt budget đã khóa. Không giảm workload, không thay threshold và không loại
run. Finding `C11-PERF-01`: production worker và Payment cùng dùng pool 10; các run chạm 10 active
connection, Hikari pending đạt 187–197, MySQL row-lock time delta đạt 336.517–347.764 ms ở run
01/02 và 337.832 ms ở run 03. Oldest pending tối đa lần lượt 43,67 s, 74,76 s và 702,87 s. Run 03
còn có mẫu backlog gauge NaN khi snapshot quá freshness deadline, nhưng reconciliation cuối vẫn
chứng minh drain đầy đủ. Cần A quyết định owner/follow-up tuning; C11 không tự sửa Payment/C07/C09.

## Hot-wallet

Hot-wallet đạt 164.722 HTTP, 85,189 RPS, p50 45,729 ms, p95 3.471,280 ms, p99 7.337,302 ms.
12.629 transfer 409 được giữ nguyên; không có 500. 94.380 transaction tương ứng 94.380 DONE event,
128.893 inbox row, zero duplicate/DEAD/missing/orphan. C10 đối chiếu 202/202 wallet, zero finding,
zero mismatch và zero negative balance. MySQL ghi nhận 76.966 row-lock wait và 3.083.692 ms
row-lock time; Hikari pending tối đa 193. Kết quả này là contention evidence, không bị diễn giải thành
zero business conflict.

## Evidence và reproduction

- Machine-readable aggregate: `benchmark/evidence/C11-B/aggregate-summary.json`.
- Per-run summary, k6 summary, sampler, reconciliation và Phase 2 verification nằm dưới từng thư mục run.
- Raw manifest/checksum: `benchmark/evidence/C11-B/campaign-manifest.json`.
- Lệnh chạy được ghi trong `benchmark/c11/README.md`.
- Bốn raw CSV không vào Git. [Workflow handoff `47668956808`](https://github.com/Mango-Bird/Phase2/actions/runs/47668956808)
  đã tải qua private HTTPS staging, kiểm tra byte/SHA-256 và upload thành công bốn artifact riêng.
- Artifact: [load-run-01](https://github.com/Mango-Bird/Phase2/actions/runs/47668956808/artifacts/15995544610),
  [load-run-02](https://github.com/Mango-Bird/Phase2/actions/runs/47668956808/artifacts/15996515259),
  [load-run-03](https://github.com/Mango-Bird/Phase2/actions/runs/47668956808/artifacts/15996246013) và
  [hot-wallet-run-01](https://github.com/Mango-Bird/Phase2/actions/runs/47668956808/artifacts/15995677929).
  GitHub API xác nhận cả bốn chưa expired và hết hạn ngày **05/01/2027**, đúng 30 ngày yêu cầu.

Sau upload, local server/tunnel đã dừng, container tunnel bị gỡ và hai transfer secrets bị xóa.
Không URL/token nào được ghi vào Git hoặc Actions logs.

CI candidate `1d8f190958b788299c840d756b24a959c74d5c62`: push run
[`47669448244`](https://github.com/Mango-Bird/Phase2/actions/runs/47669448244) và PR run
[`47669453206`](https://github.com/Mango-Bird/Phase2/actions/runs/47669453206) đều SUCCESS. Artifact
JUnit của PR run có 54 XML, 371/371 PASS, 0 failure/error/skip; harness có 29/29 PASS. Lỗi CI đầu
tiên được giữ trong history: module sampler từng exit khi import nếu runner thiếu `psutil`; fix dời
dependency gate về entrypoint runtime, nên sampler thật vẫn fail rõ khi thiếu dependency còn parser
thuần có thể được unit-test trên runner tối thiểu.
