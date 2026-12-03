# Raw evidence C07-B QA05 — production scheduler

Ngày chạy: 04/12/2026 (Asia/Saigon). Workload mọi lần: outage tối thiểu 300 giây, 30.000 operations, 15.000 Payment tạo backlog 15.000, MySQL Testcontainers 8.4.13, Java 21, Hikari max pool 10, lease 30 giây. SLA recovery `<120s`. Không chạy benchmark C00-B.

| Scheduler/config | Kết quả | Drain | DONE / PENDING | Throughput | Peak pool | Ghi chú |
|---|---|---:|---:|---:|---:|---|
| continuous polling cũ, 6 loops, batch 50 | không còn hợp lệ cho QA05 scheduler | 97–102s | 15.000 / 0 | — | — | bỏ qua fixed delay |
| fixed delay 1.000 ms, 6 loops, batch 50 | FAIL | 120.004s | 10.500 / 4.500 | 87,50/s | 6/10 | application default cũ |
| fixed delay 100 ms, 6 loops, batch 50 | FAIL | 120.266s | 14.900 / 100 | 123,89/s | 6/10 | thiếu margin |
| fixed delay 100 ms, 7 loops, batch 50 | FAIL | 120.019s | 8.744 / 6.256 | 72,85/s | 7/10 | contention tăng, không chọn |
| fixed delay 100 ms, 6 loops, batch 100 | PASS đơn lẻ | 118.564s | 15.000 / 0 | 126,51/s | 6/10 | margin 1,436s, không ổn định |
| fixed delay 100 ms, 6 loops, batch 200 | FAIL SLA | 120.104s | 15.000 / 0 | 124,89/s | 6/10 | hoàn tất nhưng vượt SLA |
| fixed delay 50 ms, 6 loops, batch 100 | PASS rồi FAIL | 113.576s / 120.061s | 15.000 / 0 | 132,07 / 124,94/s | 6/10 | không ổn định |
| fixed delay 50 ms, 8 loops, batch 100, idle 1s | PASS ×2 | 79.547s / 104.864s | 15.000 / 0 | 188,57 / 143,04/s | 8/10 | stability topology |
| **final: một production worker, concurrency 8, batch 100, active 50 ms, idle 1s** | **PASS** | **94.009s** | **15.000 / 0** | **159,56/s** | **8/10** | exact lifecycle/config implementation |

Final raw lines:

```text
C07_QA05_OUTAGE outage_ms=300029 requests=30000 reads_ok=15000 payments_ok=15000 failures=0 failure_types={} backlog=15000 payment_p95_ms=59 payment_max_ms=378
C07_QA05_SCHEDULER implementation=scheduleWithFixedDelay worker_instances=1 scheduler_concurrency=8 initial_delay_ms=0 poll_delay_ms=50 batch_size=100 lease_ms=30000 max_attempts=5 idle_poll_interval_ms=1000 retry_jitter_max_ms=250 hikari_max_pool=10 hikari_min_idle=10 hikari_peak_active=8 mysql_version=8.4.13 java_version=21.0.10 os=Windows 11 os_arch=amd64 processors=12 max_heap_bytes=536870912
C07_QA05 outage_ms=300029 recovery_workers=8 requests=30000 reads_ok=15000 payments_ok=15000 failures=0 failure_types={} payment_p95_ms=59 payment_max_ms=378 backlog=15000 drain_ms=94009 throughput_eps=159.56 events=15000 done=15000 pending=0 claimed=0 dead=0 notifications=22500 duplicates=0
```

Giới hạn: Testcontainers không xuất DB CPU telemetry đủ tin cậy. Không suy diễn hay tạo số CPU; dùng peak connections, deadlock logs, latency và throughput thực. Contract vẫn PROPOSED, chờ A review cấu hình concurrency 8/batch 100/active 50 ms/idle 1 giây.

Full-suite sample của cùng production component: outage 300,013 ms; Payment 15.000/15.000, p95 33 ms, max 405 ms; drain 78,914 ms; throughput 190,08 event/s; 15.000 DONE; 0 PENDING/CLAIMED/DEAD/duplicate; Hikari peak 8/10. Full backend 353/353 PASS, 0 failures/errors/skips trong 14m10s.
