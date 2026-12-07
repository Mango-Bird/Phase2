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

### Giới hạn đo của load-run-03

Raw evidence ghi planned duration **1.920 s**, nhưng timestamp workload đầu/cuối trải **2.678 s**;
sampler chạy **2.704,582 s** với 232 timestamp. `latencyMs.max` đạt **705.322,846 ms**. RAM host
chạm **98,2%**, available RAM thấp nhất **228.622.336 byte** (228,622 MB; 218,031 MiB). Khoảng
cách sampler trung bình là **11,708 s**, p95 **9,740 s**, và khoảng cách lớn nhất **705,394 s**.

Các con số trên là quan sát trực tiếp: host gần cạn RAM và cả workload lẫn sampler đều có khoảng
ngưng dài. Việc host saturation/scheduling delay làm nhiễu latency là một giả thuyết phù hợp với
evidence, nhưng r1 không có telemetry đủ để chứng minh host stall là nguyên nhân duy nhất, cũng không
thể quy toàn bộ regression cho application. Vì contract khóa ba run, run 03 vẫn thuộc official median.

Sensitivity không chính thức: nếu chỉ nhìn run 01 và 02, median p95 là **1.171,191 ms**, tăng
**227,554%** so với C00 median 357,556 ms; riêng run 01 đã tăng **39,631%**, run 02 tăng
**415,478%**. Median RPS hai run là **92,177**, thay đổi khoảng **-0,406%**. Phân tích này không
thay thế official aggregate, nhưng cho thấy QA08 p95 vẫn FAIL ngay cả khi không xét run 03.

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
connection, Hikari pending đạt 190/187/197, MySQL row-lock time delta đạt
336.517/347.764/337.832 ms. Oldest pending tối đa lần lượt 43,67 s, 74,76 s và 702,87 s. Run 03
có ba sample non-finite cho outbox-events gauge và một sample cho oldest-pending-age khi snapshot quá
freshness deadline; derived summary loại chúng khỏi thống kê, đếm riêng và giữ JSON strict, còn
reconciliation cuối vẫn chứng minh drain đầy đủ. Đây là evidence về contention/resource pressure và
các bottleneck candidate, không chứng minh
pool size là nguyên nhân duy nhất. Cần A quyết định owner/follow-up tuning và C11-B r2; PR r1 không
sửa Payment/C07/C09, pool, worker concurrency hay budget.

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

Workflow upload one-off chứa SHA/byte-size cố định chỉ phục vụ r1, không có consumer khác trong
repository và không thể chạy lại sau khi hai secret đã xóa. Workflow được gỡ khỏi candidate sửa
review trước merge; bốn artifact đã upload và các link trên không bị xóa. Từ r2, raw sampler CSV nên
được đưa vào archive/artifact cùng manifest và checksum; Git chỉ giữ summary, manifest, checksum và
artifact reference. Toàn bộ sampler/raw r1, kể cả `INVALID_INTERRUPTED`, vẫn được giữ nguyên trong
lần review này.

Required CI r1 run [`47671044902`](https://github.com/Mango-Bird/Phase2/actions/runs/47671044902)
đã SUCCESS trên head `7759388a16de4a244b3a6ca5a299b810c057f57c`. Review-fix head
`9687c2017f7aebd1947fe722a07f36dddb49d52f` cũng có push run
[`47891110877`](https://github.com/Mango-Bird/Phase2/actions/runs/47891110877) và PR run
[`47891124160`](https://github.com/Mango-Bird/Phase2/actions/runs/47891124160) đều SUCCESS; CI
artifact có 371/371 test PASS, 0 failure/error/skip. Kết quả của mỗi SHA được ghi riêng, không suy diễn
cho commit sau. Lỗi CI đầu tiên được giữ trong history: module sampler từng exit khi import nếu runner
thiếu `psutil`; fix dời dependency gate về entrypoint runtime, nên sampler thật vẫn fail rõ khi thiếu
dependency còn parser thuần có thể được unit-test trên runner tối thiểu.
