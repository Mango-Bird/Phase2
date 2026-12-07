# C11-B — Review remediation evidence r1

Ngày xác minh: 08/12/2026 (Asia/Saigon). Đây là evidence cho harness/evidence review của A, không
thay thế official campaign r1 và không phải acceptance.

## Kết quả kiểm thử

- Python harness regression: **45/45 PASS**, 0 failure/error/skip.
- PowerShell parser: `run-c11.ps1` và `run-failure-campaign.ps1` đều 0 syntax error.
- Strict JSON: Python strict parser và PowerShell `ConvertFrom-Json` đều đọc thành công **25/25**
  JSON dưới `benchmark/evidence/C11-B`; `jq` không có trong môi trường Windows này.
- Targeted Gradle sau `cleanTest`: `ArchitectureRuleProofTest` **12/12 PASS**. JUnit evidence chỉ
  quan sát đúng suite được yêu cầu, 1 XML, 0 unexpected/missing suite.
- MySQL 8.4 tách biệt: truy vấn thật trả outbox `0/0/0/0/0` trên DB rỗng,
  `0/0/1/0/1` khi toàn DONE, `1/0/0/0/1` khi PENDING, và `0/0/0/1/1` khi DEAD.
  Parser regression còn kiểm tra done/event mismatch, SQL `NULL`, malformed output và file/query
  không tồn tại đều không thể PASS.
- Official RPS/p95 và mandatory result của cả bốn run không đổi sau regeneration. Aggregate vẫn
  `allRunMandatoryGatesPassed=true`, throughput gate PASS, p95 gate FAIL, QA08 FAIL.

## Review behavior đã xác minh

- `NaN`, `+Infinity`, `-Infinity` không tham gia min/avg/max; finite sample vẫn được tổng hợp,
  non-finite được đếm riêng, và all-non-finite dùng JSON `null` thay vì số 0 giả.
- C11 sampler chỉ tạo Prometheus source khi có `--disable-actuator`; regression chứng minh legacy
  `localhost:8080` không được gọi.
- Drain timeout được ghi FAILED trong manifest, các evidence step độc lập vẫn được thử, summary vẫn
  được ghi và trả nonzero.
- Failure campaign chạy `cleanTest`, yêu cầu exact targeted suite list, ghi exit/count/error vào
  manifest trước khi propagate failure.
- SQL dùng `COALESCE` tại nguồn và gate yêu cầu `DONE == event count` bên cạnh zero
  PENDING/CLAIMED/DEAD, zero missing/orphan/duplicate và reconciliation hiện hữu.

## Hygiene và giới hạn

Run upload `47668956808` và bốn raw artifacts đã được xác minh còn tồn tại, chưa expired, retention
đến 05/01/2027. Workflow upload one-off hardcode r1 được gỡ vì secrets đã xóa và không có consumer;
artifact không bị xóa. Bảy sampler CSV r1 (gồm interrupted/smoke) được giữ nguyên; r2 nên archive
sampler CSV cùng checksum/manifest thay vì tiếp tục tăng Git history.

Không có file nào dưới `digitalwallet-system/` bị sửa. Không chạy lại benchmark, không sửa raw CSV,
không loại run 03/409/QA05 failure/`INVALID_INTERRUPTED`. `C11-PERF-01` và QA08 FAIL vẫn là blocker
để A quyết định follow-up tuning và C11-B r2.
