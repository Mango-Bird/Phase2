# Runbook C07-B — worker và backlog recovery

## Cấu hình chuẩn

Worker mặc định tắt để rollout có chủ đích. Topology đã qua QA05 là **một worker-enabled application instance** với `APP_OUTBOX_WORKER_CONCURRENCY=8`, batch 100, active fixed delay 50 ms, idle DB poll 1 giây, lease 30 giây, max attempts 5 và jitter tối đa 250 ms. Tám scheduler loops dùng chung Hikari pool tối đa 10 connection; không nhân thêm worker-enabled replica nếu chưa đo lại DB pressure và recovery SLA. Đặt `APP_OUTBOX_WORKER_OWNER` ổn định/dễ truy vết. Reserve tạo UUID token và lease nhưng chưa tăng attempts. Chỉ token hiện hành được activate ngay trước handler; activation commit `attempts+1` và gia hạn lease. Token là fencing authority cho process/fail/DONE.

Active delay 50 ms chỉ áp dụng khi poll trước có work hoặc gặp lỗi transient. Sau poll rỗng, worker backoff DB claim theo `APP_OUTBOX_WORKER_IDLE_POLL_INTERVAL=1s`; scheduler vẫn dùng `scheduleWithFixedDelay`, nhưng không tạo 160 idle claim/giây. Cấu hình production tương ứng:

```text
APP_OUTBOX_WORKER_ENABLED=true
APP_OUTBOX_WORKER_CONCURRENCY=8
APP_OUTBOX_WORKER_BATCH_SIZE=100
APP_OUTBOX_WORKER_POLL_INTERVAL=50ms
APP_OUTBOX_WORKER_IDLE_POLL_INTERVAL=1s
APP_OUTBOX_WORKER_LEASE=30s
APP_OUTBOX_WORKER_MAX_ATTEMPTS=5
APP_OUTBOX_WORKER_RETRY_JITTER_MAX=250ms
DB_MAX_POOL_SIZE=10
```

## Preflight migration V4/V6/V7 (PROPOSED — cần A duyệt trước rollout)

Không chạy migration trước khi lưu backup đã kiểm tra và đọc history bằng tài khoản chỉ đọc:

```sql
SELECT installed_rank, version, description, type, checksum, installed_on, success
FROM flyway_schema_history
ORDER BY installed_rank;
```

- Không có V6: dùng startup bình thường; Flyway strict áp dụng V4, V6, V7 theo thứ tự.
- Có V4 và V6 SUCCESS: startup bình thường; V7 kiểm tra hai bảng đã có và no-op.
- Có V6 SUCCESS nhưng thiếu V4: chỉ deploy candidate có `Phase2FlywayMigrationStrategy` sau khi A duyệt policy. Preflight phải thấy V4 là migration IGNORED duy nhất. Strategy giữ `outOfOrder=false`, không sửa history/checksum và V7 tạo cả hai bảng. Không chạy raw Flyway CLI vì nó không có exact-history guard.
- Có gap khác, migration failed/missing, checksum mismatch, hoặc chỉ một trong `notifications`/`outbox_replay_audit` tồn tại: dừng rollout. Không dùng `repair`, manual history update, baseline lại, DROP hoặc bật out-of-order.

Sau startup, xác minh V7 SUCCESS, Flyway validation qua strategy, Hibernate `ddl-auto=validate`, đủ hai bảng/constraint/index và dữ liệu wallet/payment/outbox/reconciliation trước rollout không đổi. Restart một lần với worker tắt; sau đó mới bật worker theo topology đã nghiệm thu. Database đích không truy cập được phải ghi `UNKNOWN`, không suy diễn từ Testcontainers hoặc GitHub Actions.

## Trạng thái và xử lý sự cố

1. Xem health worker và các metric `digitalwallet.outbox.events`, `digitalwallet.outbox.oldest.pending.age`, `digitalwallet.outbox.worker.polls`, `digitalwallet.outbox.worker.events`, `digitalwallet.outbox.worker.last.success.age`, `digitalwallet.outbox.worker.up` trên management listener riêng tư.
2. Khi worker dừng, không chặn Payment nếu DB vẫn khỏe. Event PENDING tiếp tục commit nguyên tử cùng payment.
3. Khởi động lại/scale worker; reserve PENDING due và reclaim CLAIMED hết lease. Reservation chưa activate không tiêu hao retry budget. Activation đã commit nhưng worker crash sẽ giữ attempt; replica mới reclaim bằng token mới. Không sửa token/status bằng tay.
4. Theo dõi pending/claimed về 0, DEAD, Hikari active connections và tốc độ drain. Production-scheduler QA05 cho backlog 15.000 đạt 79,547–104,864 giây; final single-component run đạt 94,009 giây, peak 8/10 connection. Mặc định cũ 1 giây/6 loops chỉ đạt 10.500/15.000 trong 120 giây. Sáu loops với batch 100/delay 50 ms không ổn định (113,576 giây rồi 120,061 giây), nên không dùng làm deployment guidance.
5. Với DEAD, điều tra `last_error` an toàn. Admin gọi `DeadEventReplayApi`; thao tác audit + reset PENDING cùng transaction. Không xóa event/inbox và không đổi eventId.

## Shutdown và rollback

Graceful shutdown ngừng scheduler và chờ tối đa lease. Nếu process chết trước activation, lease hết hạn cho phép reclaim với attempts giữ nguyên. Nếu chết sau activation/handler start, attempt đã tiêu hao và lần activation sau dùng budget kế tiếp. Token cũ không thể release, retry, DONE hoặc fail row đã được token mới reclaim. Rollback application không rollback/drop V4/V7; giữ toàn bộ outbox, notification và audit để forward recovery.
