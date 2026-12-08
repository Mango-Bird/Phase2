# C12-B verification harness

`verify-handoff.ps1` dựng hai MySQL 8.4 volume độc lập, build đúng source SHA, chạy business
flows, worker recovery, reconciliation, backup, restore và đối chiếu dữ liệu. Port HTTP/management
chỉ bind `127.0.0.1`. Script sinh secret trong memory, không ghi dump hay secret vào Git, và chỉ dọn
Docker project `c12b-handoff` do chính nó tạo.

```powershell
git status --short
.\operations\c12\verify-handoff.ps1
Get-Content -Raw digitalwallet-docs/phase2/evidence/c12-b-operational-verification-r1.json |
  ConvertFrom-Json | Select-Object mandatoryPassed,failures
```

Gate đầu tiên từ chối chạy nếu worktree bẩn ngoài file evidence của harness. Không chạy cùng một
benchmark chính thức trên host. Dump tạm bị xóa trong `finally`; JSON chỉ chứa checksum, byte size,
duration và aggregate counts. Muốn giữ một dump cho vận hành phải dùng secret storage được duyệt,
không thêm dump vào repository.

`snapshot.sql` chỉ đọc aggregate counts/sums và Flyway versions; không xuất PII hoặc credential.

