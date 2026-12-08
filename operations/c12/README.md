# C12-B verification harness

`verify-handoff.ps1` hỗ trợ Windows PowerShell 5.1 và PowerShell 7, dựng các MySQL 8.4 volume độc
lập, build đúng source SHA, chạy business
flows, worker recovery, reconciliation, backup, restore và đối chiếu dữ liệu. Port HTTP/management
chỉ bind `127.0.0.1`. Script sinh secret trong memory, không ghi dump hay secret vào Git, và chỉ dọn
Docker project `c12b-handoff` do chính nó tạo.

```powershell
git status --short
.\operations\c12\test-verification-support.ps1
.\operations\c12\verify-handoff.ps1
Get-Content -Raw digitalwallet-docs/phase2/evidence/c12-b-operational-verification-r3.json |
  ConvertFrom-Json | Select-Object mandatoryPassed,failures
```

Gate đầu tiên từ chối chạy nếu worktree bẩn ngoài file evidence của harness. Không chạy cùng một
benchmark chính thức trên host. Dump tạm bị xóa trong `finally`; JSON chỉ chứa checksum, byte size,
duration và aggregate counts. Dump/restore dùng `mysqldump --result-file` trong container và
`docker cp`, không đi qua PowerShell text pipeline. Muốn giữ một dump cho vận hành phải dùng secret storage được duyệt,
không thêm dump vào repository.

`backup-compose-mysql.ps1` và `restore-compose-mysql.ps1` là primitive đã kiểm chứng cho root Compose
service `mysql`. Chúng tạo MySQL option file mode 600 từ environment bên trong container, xóa option
file ngay khi native client kết thúc, kiểm tra exit code/non-empty/SHA-256 và không in credential.

`snapshot.sql` chỉ đọc aggregate counts/sums và Flyway versions; không xuất PII hoặc credential.
