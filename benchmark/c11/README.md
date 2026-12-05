# C11-B final benchmark harness

This directory is isolated from the immutable C00-B baseline. The Compose project uses dedicated
containers, ports and a dedicated volume. `run-c11.ps1` creates secrets in the OS temporary
directory, never in Git, and removes that file in `finally`.

Official runs use the unchanged C00 load profiles: 200 accounts, 100 target RPS, 120-second ramp
(the recorded warm-up), 1,800-second hold, and either 50 receiving wallets (`load`) or one shared
receiver (`hot-wallet`). The Phase 2 application runs Flyway, the production C07 scheduler (8
workers, batch 100, 50 ms active/1 s idle polling, 30 s lease, five attempts), and the C09
management listener. MySQL, SUT and k6 are separate containers on one Docker Desktop host.

Examples from the repository root:

```powershell
# Harness validation only (not official evidence)
.\benchmark\c11\run-c11.ps1 -RunName smoke-validation -Profile smoke

# Official campaign; do not shorten these runs
.\benchmark\c11\run-c11.ps1 -RunName load-run-01 -Profile load -Official
.\benchmark\c11\run-c11.ps1 -RunName load-run-02 -Profile load -Official
.\benchmark\c11\run-c11.ps1 -RunName load-run-03 -Profile load -Official
.\benchmark\c11\run-c11.ps1 -RunName hot-wallet-run-01 -Profile hot-wallet -Official
```

Large `k6_raw.csv` files remain ignored by Git. The runner records their byte length and SHA-256;
publish them through the repository's Actions artifact handoff with 30-day retention. Never place
the temporary environment file or monitoring JWT in an artifact.
