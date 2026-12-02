# Runbook C07-B — worker và backlog recovery

## Cấu hình chuẩn

Worker mặc định tắt để rollout có chủ đích. Khi bật, dùng batch 50, poll 1 giây, lease 30 giây, max attempts 5 và jitter tối đa 250 ms. Mỗi replica phải có `APP_OUTBOX_WORKER_OWNER` ổn định/dễ truy vết; claim token UUID mới ở mỗi attempt mới là fencing authority.

## Trạng thái và xử lý sự cố

1. Xem health worker và các metric `digitalwallet.outbox.events`, `digitalwallet.outbox.oldest.pending.age`, `digitalwallet.outbox.worker.polls`, `digitalwallet.outbox.worker.events`, `digitalwallet.outbox.worker.last.success.age`, `digitalwallet.outbox.worker.up` trên management listener riêng tư.
2. Khi worker dừng, không chặn Payment nếu DB vẫn khỏe. Event PENDING tiếp tục commit nguyên tử cùng payment.
3. Khởi động lại/scale worker; claim PENDING due và CLAIMED hết lease. Không sửa token/status bằng tay.
4. Theo dõi pending/claimed về 0, DEAD và tốc độ drain. Campaign local cho thấy backlog 15.000 cần 4 worker loops để đạt dưới 2 phút; hai loops không đủ capacity trên máy đo.
5. Với DEAD, điều tra `last_error` an toàn. Admin gọi `DeadEventReplayApi`; thao tác audit + reset PENDING cùng transaction. Không xóa event/inbox và không đổi eventId.

## Shutdown và rollback

Graceful shutdown ngừng scheduler và chờ tối đa lease. Nếu process chết, lease hết hạn cho phép replica khác reclaim; token cũ không thể DONE/fail. Rollback application không rollback/drop V4; giữ toàn bộ outbox, notification và audit để forward recovery.
