# Runbook C07-B — worker và backlog recovery

## Cấu hình chuẩn

Worker mặc định tắt để rollout có chủ đích. Khi bật, dùng batch 50, poll 1 giây, lease 30 giây, max attempts 5 và jitter tối đa 250 ms. Mỗi replica phải có `APP_OUTBOX_WORKER_OWNER` ổn định/dễ truy vết. Reserve tạo UUID token và lease nhưng chưa tăng attempts. Chỉ token hiện hành được activate ngay trước handler; activation commit `attempts+1` và gia hạn lease. Token là fencing authority cho process/fail/DONE.

## Trạng thái và xử lý sự cố

1. Xem health worker và các metric `digitalwallet.outbox.events`, `digitalwallet.outbox.oldest.pending.age`, `digitalwallet.outbox.worker.polls`, `digitalwallet.outbox.worker.events`, `digitalwallet.outbox.worker.last.success.age`, `digitalwallet.outbox.worker.up` trên management listener riêng tư.
2. Khi worker dừng, không chặn Payment nếu DB vẫn khỏe. Event PENDING tiếp tục commit nguyên tử cùng payment.
3. Khởi động lại/scale worker; reserve PENDING due và reclaim CLAIMED hết lease. Reservation chưa activate không tiêu hao retry budget. Activation đã commit nhưng worker crash sẽ giữ attempt; replica mới reclaim bằng token mới. Không sửa token/status bằng tay.
4. Theo dõi pending/claimed về 0, DEAD và tốc độ drain. Sau durable attempt activation, campaign local cho thấy backlog 15.000 cần 6 worker loops để có margin dưới 2 phút. Bốn workers chỉ hoàn tất 13.600/15.000 trong 120 giây; năm workers hoàn tất sát mốc khoảng 120,075 ms và không đạt strict gate.
5. Với DEAD, điều tra `last_error` an toàn. Admin gọi `DeadEventReplayApi`; thao tác audit + reset PENDING cùng transaction. Không xóa event/inbox và không đổi eventId.

## Shutdown và rollback

Graceful shutdown ngừng scheduler và chờ tối đa lease. Nếu process chết trước activation, lease hết hạn cho phép reclaim với attempts giữ nguyên. Nếu chết sau activation/handler start, attempt đã tiêu hao và lần activation sau dùng budget kế tiếp. Token cũ không thể release, retry, DONE hoặc fail row đã được token mới reclaim. Rollback application không rollback/drop V4; giữ toàn bộ outbox, notification và audit để forward recovery.
