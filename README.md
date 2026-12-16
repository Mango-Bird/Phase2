# Digital Wallet (Phase 2)

Đây là dự án môn học nâng cấp backend hệ thống ví điện tử từ Phase 1 lên Phase 2. Trọng tâm của Phase 2 là tái cấu trúc kiến trúc từ mô hình phân tầng truyền thống (Layered Monolith) sang **Modular Monolith kết hợp Transactional Outbox**, nhằm giải quyết các bài toán về biên giới module, độ đúng dữ liệu khi giao dịch đồng thời, chống ghi trùng khi retry, khả năng phục hồi khi lỗi nền, giám sát hệ thống và đối soát số dư trên MySQL 8.4 thật.

Lưu ý: luồng nạp/rút tiền hiện vẫn là mô phỏng nội bộ phục vụ học tập và kiểm thử, chưa tích hợp cổng ngân hàng thật.

## 1. Hướng cải tiến theo kiến trúc (Phase 1 sang Phase 2)

Ở Phase 1, hệ thống tổ chức code theo các tầng kỹ thuật (`controller`, `service`, `repository`), các nghiệp vụ gọi chéo nhau khá tự do, chưa có cơ chế chống trùng giao dịch khi client retry, chưa tách luồng thông báo bất đồng bộ, dùng `ddl-auto=update` và chưa tách cổng giám sát nội bộ.

Sang Phase 2, nhóm giữ mô hình monolith (chưa tách microservices để giữ giao dịch nội bộ gọn trong một database transaction) nhưng cải tiến sâu theo 5 trục kiến trúc sau:

### 1.1. Tách ranh giới Modular Monolith (ADR-001)
- Chia lại toàn bộ backend thành 8 module nghiệp vụ và hạ tầng rõ ràng: `identity`, `wallet`, `banking`, `payment`, `onboarding`, `notification`, `reconciliation` và `platform`.
- Quy tắc giao tiếp: các module chỉ gọi nhau qua public Java API, không import trực tiếp entity hay repository nội bộ của module khác.
- Tách riêng `onboarding` làm lớp composition cho luồng đăng ký và tạo ví ban đầu để tránh phụ thuộc vòng giữa `identity` và `wallet`.
- Khóa kiến trúc tự động bằng bộ test **ArchUnit** (gồm cả 12 negative fixture) để build tự động fail nếu có import sai hoặc dependency cycle.

### 1.2. Kiến trúc đường ghi tiền an toàn (ADR-002 và ADR-003)
- **Tách Retry Facade ra ngoài transaction boundary:** ở Phase 1, optimistic locking (`@Version`) chỉ ném HTTP 409 khi đụng độ. Phase 2 đặt lớp retry hữu hạn (tối đa 3 lần, có backoff và jitter) ở ngoài `@Transactional` để mỗi lần thử lại đều mở transaction mới, đọc lại số dư mới nhất và tránh lỗi self-invocation của Spring proxy.
- **Idempotency bền vững trong cùng transaction (`V2` `idempotency_requests`):** khóa unique theo `(actor_id, operation, key)`, lưu hash request chuẩn hóa và response snapshot nguyên tử cùng giao dịch tiền. Khi client gửi trùng (kể cả 100 request song song trên 2 instance hoặc sau khi restart app), hệ thống trả lại đúng kết quả cũ mà không ghi tiền lần hai.
- **Kiểm soát bất biến tại core:** kiểm tra giới hạn/tràn số tiền trong domain, khóa ví theo thứ tự nhất quán để triệt tiêu deadlock, và tuần tự hóa thao tác unlink ngân hàng với nạp/rút.

### 1.3. Tách xử lý bất đồng bộ bằng Transactional Outbox và Inbox (ADR-004)
- Đường ghi tiền không gửi thông báo trực tiếp mà chỉ ghi sự kiện `payment.completed.v1` vào bảng `outbox_events` (`V3`) trong cùng transaction với bảng `wallets` và `transactions`. Nếu giao dịch tiền rollback thì không có event nào lọt ra ngoài.
- Production worker chạy nền (`scheduleWithFixedDelay`, 8 luồng, batch 100, `FOR UPDATE SKIP LOCKED`, lease 30 giây, dùng UUID claim-token làm fencing để worker cũ bị treo không ghi đè được worker mới).
- Consumer ghi vào bảng `notifications` (`V4`) với khóa unique `(event_id, recipient_id, channel)` để đạt effective-once và chống trùng khi retry. Sự kiện lỗi quá 5 lần được chuyển sang `DEAD` và chỉ cho replay qua API có `ROLE_ADMIN` kèm audit.

### 1.4. Tách đường đọc lịch sử và đối soát độc lập (C08, C10)
- **Đường đọc lịch sử (`GET /api/v2/transactions`):** thay truy vấn load toàn bộ bảng ở Phase 1 bằng keyset cursor pagination theo `(created_at, id)` giảm dần (mặc định 20, tối đa 100), kèm kiểm tra quyền sở hữu chặt trên `GET /api/v2/transactions/{referenceCode}`.
- **Đối soát số dư (`reconciliation`, `V6`):** thiết kế như lệnh non-web độc lập chạy trong một transaction read-only `REPEATABLE_READ`, không khóa dòng ví, dùng số học chính xác `BigInteger` / `DECIMAL(65,0)` để phát hiện `BALANCE_MISMATCH` và `INSUFFICIENT_DATA`.

### 1.5. Tách mặt phẳng vận hành, bảo mật và migration (C02, C09, C12)
- **Management Plane riêng:** tách cổng `9091` chỉ publish trên `127.0.0.1` cho `liveness`, `readiness`, worker health và Prometheus (bắt buộc xác thực JWT), tách biệt hoàn toàn với cổng API `8080`.
- **Bảo mật cấu hình và truy vết:** bắt buộc `APP_JWT_SECRET` tối thiểu 32 byte khi khởi động production, gắn `X-Correlation-ID` xuyên suốt request/MDC/log, không trả stacktrace nội bộ ra client.
- **Schema ownership rõ ràng:** thay `ddl-auto=update` bằng Flyway (`V1, V2, V3, V4, V6, V7`) với `baselineOnMigrate=false`, `outOfOrder=false` và Hibernate `ddl-auto=validate`.

### Sơ đồ tổng quan kiến trúc Phase 2

```text
Client / k6
   |
   | HTTP :8088 -> Nginx Gatekeeper & Throttling (429, block /actuator, max 64KB)
   v
[gateway: nginx 1.27] --- HTTP :8080 (JWT + X-Correlation-ID + Idempotency-Key) --->
   |
   v
+-------------------------------------------------------------------+
|  Digital Wallet Modular Monolith (Spring Boot, Java 21)           |
|                                                                   |
|  [identity]   [onboarding] ---> [wallet] <--- [banking]           |
|                                     ^             ^               |
|  [payment] (Retry Facade outside Tx)|-------------+               |
|      |  (1 DB Tx: idempotency + balance + transaction + outbox)   |
|      v                                                            |
|  [platform: outbox worker (8 loops, SKIP LOCKED, lease/fencing)]  |
|      |  (async, at-least-once)                                    |
|      v                                                            |
|  [notification: idempotent inbox]     [reconciliation: CLI job]   |
+-------------------------------------------------------------------+
   |                                           |
   | JDBC (HikariCP, pool=10)                  | Management :9091 (127.0.0.1)
   v                                           v
[MySQL 8.4 + Flyway V1..V7]          [Health / Authenticated Prometheus]
```

### 1.6. Các mẫu kiến trúc (Design Patterns) đã áp dụng

| Pattern | Nhóm chất lượng | Cách áp dụng trong dự án |
|---|---|---|
| **Gatekeeper** | Bảo mật | Reverse proxy Nginx (`operations/nginx/default.conf`, service `gateway` trên port `8088`) đứng trước app: chặn hoàn toàn truy cập ngoài vào `/actuator` (403), giới hạn kích thước body tối đa 64 KB, ẩn `server_tokens` và gắn header bảo mật (`X-Content-Type-Options`, `X-Frame-Options`, `Referrer-Policy`). |
| **Throttling** | Hiệu năng và chịu tải | Nginx áp dụng `limit_req_zone` theo IP nguồn: giới hạn chặt `5 req/s` (`burst=5`) cho `/api/v1/auth/` và `30 req/s` (`burst=20`) cho `/api/`, vượt ngưỡng trả `429 Too Many Requests` (JSON + `Retry-After: 1`) để tự vệ khi bị spam/quá tải. |
| **Retry** | Độ tin cậy | Luồng Payment tách Retry Facade ngoài `@Transactional` (tối đa 3 lần, backoff + jitter, chỉ retry optimistic conflict/deadlock, không retry lỗi nghiệp vụ, đi kèm Idempotency để an toàn). Outbox Worker retry tối đa 5 lần (backoff 1/2/4/8 giây + jitter) rồi chuyển `DEAD`. |
| **Health Endpoint Monitoring** | Độ tin cậy | Tách `/actuator/health/liveness` (không gọi DB, dùng cho Docker `HEALTHCHECK` để tránh restart oan), `/actuator/health/readiness` (kiểm tra DB) và `/actuator/health/worker` (tách lỗi worker khỏi readiness của Payment). Endpoint mở trên port nội bộ `9091` (`127.0.0.1`), kết hợp `OutboxMetricsCollector` cache snapshot nền mỗi 5 giây để tránh làm nặng DB khi scrape. |
| **Bulkhead** *(một phần)* | Độ tin cậy | Đã cô lập `outbox-metrics-pool` (`maximumPoolSize=1`, `readOnly=true`, timeout 1.500 ms) trong `OutboxMetricsDataSource` để việc đo metrics không tranh chấp pool với Payment. Phần Outbox Worker hiện vẫn dùng chung pool 10 kết nối với Payment và là mục tiêu áp dụng tiếp ở `C11-PERF-01`. |
| **Queue-Based Load Leveling** *(biến thể Outbox)* | Hiệu năng và chịu tải | Dùng bảng `outbox_events` làm hàng đợi bền vững giữa Payment và Notification (`FOR UPDATE SKIP LOCKED`, batch 100). Khi tải dồn hoặc tắt worker 5 phút (QA05), 15.000 event được giữ trong hàng đợi mà không ảnh hưởng luồng thanh toán, sau đó worker rút đều tay để xả hết backlog. |

Các mẫu dành cho kiến trúc nhiều microservice hoặc hệ thống đa vùng (như API Gateway Routing/Aggregation, Sidecar, BFF, Ambassador, Circuit Breaker cho dịch vụ ngoài, Valet Key, Geode) hiện chưa áp dụng vì hệ thống đang giữ mô hình Modular Monolith một ứng dụng, nạp/rút là mô phỏng nội bộ và không có luồng upload file lớn.

## 2. Số liệu đo benchmark so với Phase 1

Nhóm giữ nguyên cấu hình tải từ bài đo baseline Phase 1 (`C00-B`) để so sánh trực tiếp trên cùng máy đo (Windows, Intel Core i5-12450HX, 12 luồng CPU, MySQL 8.4.13, k6 chạy container riêng, `DB_MAX_POOL_SIZE=10`):

- **Kịch bản Standard:** 200 tài khoản, mục tiêu 100 request/giây, 50 ví nhận, ramp-up 120 giây, giữ tải 1.800 giây (tổng 1.920 giây), chạy 3 lần và lấy giá trị trung vị (median).
- **Kịch bản Hot-wallet:** 200 tài khoản cùng chuyển tiền vào 1 ví nhận duy nhất trong 1.920 giây để ép xung đột cao.

### Kịch bản Standard (median 3 lần chạy)

| Chỉ số | Phase 1 (C00-B) | Phase 2 (C11-B) | Nhận xét |
|---|---:|---:|---|
| Throughput (RPS) | 92,55 | 90,74 | Giảm 1,96% (đạt ngưỡng không giảm quá 10%) |
| Latency p50 | 8,50 ms | 15,25 ms | Tăng do thêm idempotency và ghi outbox cùng transaction |
| Latency p95 | 357,56 ms | 1.843,12 ms | Tăng 415,48% (vượt ngưỡng +10%, mở issue `C11-PERF-01`) |
| Latency p99 | 4.441,38 ms | 5.360,18 ms | Tăng 20,69% |
| Lỗi bất ngờ (Unexpected failures) | 413 | 1 | Giảm 99,76% (Phase 1: 374/422/413; Phase 2: 1/1/0) |
| MySQL Deadlocks | 54 / 71 / 64 | 0 / 0 / 0 | Giảm 100%, không còn deadlock |
| Lỗi HTTP 500 | Có phát sinh | 0 | Không còn lỗi 500 trên cả 3 lần chạy |

### Kịch bản Hot-wallet (1 ví nhận)

| Chỉ số | Phase 1 (C00-B) | Phase 2 (C11-B) | Nhận xét |
|---|---:|---:|---|
| Tổng request HTTP | 176.909 | 164.722 | Chạy đủ 1.920 giây, k6 exit 0 |
| Throughput (RPS) | 91,47 | 85,19 | Giảm 6,86% |
| Latency p95 | 1.807,28 ms | 3.471,28 ms | Tăng do tranh chấp pool DB và row lock |
| Lỗi HTTP 500 | 6.656 | 0 | Loại bỏ hoàn toàn lỗi 500 |
| MySQL Deadlocks | 6.656 | 0 | Loại bỏ hoàn toàn deadlock |
| Tổng lỗi bất ngờ | 14.075 | 12.629 | Phase 1 gồm 7.419 mã 409 + 6.656 mã 500; Phase 2 chỉ còn 409 do xung đột |
| Toàn vẹn dữ liệu sau tải | Chưa có outbox/reconcile | 0 lệch sổ, 0 âm tiền | 94.380 giao dịch khớp 94.380 outbox DONE, 128.893 inbox, 0 trùng |

### Khả năng phục hồi và kiểm thử tự động

- **Worker outage recovery (QA05):** tắt worker 5 phút trong khi hệ thống vẫn xử lý liên tục 15.000/15.000 giao dịch thanh toán thành công (0 lỗi). Khi bật lại, worker xử lý hết 15.000 event tồn đọng trong **84 đến 92 giây** (đạt ngưỡng dưới 120 giây), 0 DEAD và 0 thông báo trùng.
- **Kiểm thử tự động:** Backend `gradlew clean build` trên Testcontainers MySQL 8.4 đạt **371/371 test PASS** (0 lỗi, 0 bỏ qua); Python benchmark harness đạt **45/45 test PASS**; PowerShell C12 verification support đạt **18/18 assertion PASS** trên cả Windows PowerShell 5.1 và PowerShell 7.7.

> **Lưu ý về phương pháp đo (n = 3):** 3 lần chạy Standard đủ để khẳng định chắc chắn các thay đổi có biên độ lớn và nhất quán trên cả 3/3 lần (triệt tiêu deadlock, xóa sổ HTTP 500, và p95 vượt trần +10% ngay cả ở lần chạy tốt nhất là 499,26 ms). Tuy nhiên do chạy chung máy Windows với Docker Desktop (6 GiB RAM) nên độ biến thiên giữa các lần chạy còn cao (CV p95 = 59,47%; lần chạy 3 bị cạn RAM host 98,2%). Số liệu này dùng để so sánh trực tiếp với baseline Phase 1 và phát hiện nút cổ chai, không phải con số capacity tuyệt đối trên server cô lập.

## 3. Hướng cải tiến kiến trúc tiếp theo (sau mốc C12-A)

Tại mốc nghiệm thu [C12-A](digitalwallet-docs/phase2/contracts/C12-A-r1.md), nhóm quyết định **hoãn release (NO-GO)** vì nút cổ chai hiệu năng `C11-PERF-01` (QA08 FAIL) và xác định lộ trình cải tiến kiến trúc tiếp theo như sau:

1. **Áp dụng Bulkhead cô lập tài nguyên DB giữa đường đồng bộ và worker nền (`C11-PERF-01`):** hiện tại 8 luồng outbox worker và toàn bộ request thanh toán đang dùng chung một HikariCP pool 10 kết nối (khi tải cao, hàng chờ Hikari lên tới 187 đến 197 request và thời gian chờ row lock tăng mạnh). Hướng xử lý là tách connection pool riêng cho worker (tương tự cách đã tách `outbox-metrics-pool`) hoặc điều chỉnh lại budget `DB_MAX_POOL_SIZE`, số luồng worker và chu kỳ poll/batch, sau đó chạy lại benchmark vòng r2 (tách máy chạy k6 khỏi máy SUT nếu có thể).
2. **Hoàn thiện giao diện vận hành cho DEAD replay:** bổ sung CLI hoặc admin HTTP adapter cho `DeadEventReplayApi` (vẫn giữ bắt buộc `ROLE_ADMIN`, kiểm tra trạng thái và ghi audit) để thay thế bước escalate thủ công hiện tại.
3. **Mở rộng tích hợp ngân hàng thật và sổ kép (nếu phát triển tiếp thành sản phẩm thực tế):** thêm `BankGatewayPort` theo mô hình bất đồng bộ (trạng thái `PENDING`/`SUCCEEDED`/`FAILED`, callback idempotent, tuyệt đối không giữ DB transaction khi gọi mạng ngoài) và bổ sung bảng bút toán sổ kép (double-entry ledger).

## 4. Cấu trúc repository

| Thư mục | Nội dung |
|---|---|
| `digitalwallet-system` | Mã nguồn backend Java 21, Spring Boot, JPA, Flyway và JWT |
| `digitalwallet-database` | Schema SQL kế thừa từ Phase 1 làm đầu vào migration |
| `digitalwallet-docs` | Tài liệu thiết kế, ADR, contract từng đợt C00 đến C12, runbook và evidence |
| `digitalwallet-stress-test` | Kịch bản k6 và script giám sát tài nguyên |
| `benchmark` | Script chạy benchmark, tổng hợp số liệu và dữ liệu đo C00 / C11 |
| `operations` | Script kiểm chứng triển khai, backup và restore cho C12 |

## 5. Cách chạy ứng dụng và kiểm thử

Yêu cầu máy đã cài Docker Desktop (hoặc Docker Engine + Compose) và JDK 21 nếu chạy Gradle trực tiếp.

### Chạy bằng Docker Compose

Tại thư mục gốc của repository, tạo file `.env` từ `.env.example`, điền mật khẩu DB và `APP_JWT_SECRET` (tối thiểu 32 byte ngẫu nhiên), sau đó khởi chạy:

```powershell
Copy-Item .env.example .env
# Cập nhật mật khẩu DB và APP_JWT_SECRET trong .env
docker compose up -d --build
```

- Nginx Gatekeeper & Throttling Proxy: `http://127.0.0.1:8088` (kiểm thử nhanh Gatekeeper 403 + Throttling 429 bằng `.\operations\nginx\test-throttling.ps1`). Lưu ý: `docker-compose.yml` vẫn giữ cổng `127.0.0.1:8080` của `app` cho môi trường dev và script kiểm chứng local; khi triển khai thực tế cần đóng cổng `8080` của `app` ra ngoài để ép toàn bộ traffic đi qua `gateway`.
- Swagger UI (trực tiếp app dev): [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html)
- Health check nội bộ (chỉ mở trên localhost): `http://127.0.0.1:9091/actuator/health/liveness` và `http://127.0.0.1:9091/actuator/health/readiness`

Xem log và dừng container:

```powershell
docker compose logs -f app
docker compose down
```

### Chạy bộ test

```powershell
# Backend tests (cần Docker đang chạy cho Testcontainers MySQL 8.4)
cd digitalwallet-system
.\gradlew.bat test

# Benchmark harness tests (từ thư mục gốc)
cd ..
python -m unittest discover -s benchmark/tests -v

# C12 PowerShell verification tests
.\operations\c12\test-verification-support.ps1
```

## 6. Tài liệu trong dự án

- [Kế hoạch triển khai Phase 2](digitalwallet-docs/phase2_implementation_plan.md)
- [Phân công công việc và contract v2](digitalwallet-docs/phase2/contracts/work-orders-v2.md)
- [Kiến trúc và public contracts v1 (C01-A)](digitalwallet-docs/phase2/contracts/architecture-contracts-v1.md)
- Các quyết định kiến trúc: [ADR-001 Modular Monolith](digitalwallet-docs/phase2/adr/ADR-001-modular-monolith.md), [ADR-002 Transaction Retry](digitalwallet-docs/phase2/adr/ADR-002-transaction-retry.md), [ADR-003 Idempotency](digitalwallet-docs/phase2/adr/ADR-003-idempotency.md), [ADR-004 Outbox](digitalwallet-docs/phase2/adr/ADR-004-outbox.md)
- [Khảo sát hiện trạng từ Phase 1](digitalwallet-docs/phase2_assessment.md)
- [Báo cáo baseline Phase 1 (C00-B)](benchmark/baseline.md)
- [Báo cáo benchmark cuối Phase 2 (C11-B)](digitalwallet-docs/phase2/evidence/c11-b-final-benchmark-r1.md)
- [Mục lục bàn giao vận hành (C12-B)](digitalwallet-docs/phase2/c12-b-handoff-summary.md)
- [Runbook triển khai và vận hành](digitalwallet-docs/phase2/runbooks/c12-b-operations-handoff.md)
- [Checklist release và rollback](digitalwallet-docs/phase2/runbooks/c12-b-release-rollback-checklist.md)
- [Hồ sơ nghiệm thu cuối và quyết định release (C12-A)](digitalwallet-docs/phase2/contracts/C12-A-r1.md)
- Tài liệu Phase 1 (tham chiếu): [Kiến trúc](digitalwallet-docs/architecture.md), [Nghiệp vụ](digitalwallet-docs/business.md), [API contract](digitalwallet-docs/apicontract.md), [Phân tích DB](digitalwallet-docs/dbanalysis.md)
