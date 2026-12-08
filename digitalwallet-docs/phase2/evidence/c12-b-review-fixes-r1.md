# C12-B PR #20 review-fix evidence r1

Review source: `pullrequestreview-6242784604`. Contract remains **PROPOSED / NOT ACCEPTED** and
release remains **NO-GO**. Existing r1 evidence is unchanged.

## PowerShell compatibility regression

Exact command on 2026-12-09 Asia/Saigon:

```powershell
pwsh.exe -NoProfile -File .\operations\c12\test-verification-support.ps1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\operations\c12\test-verification-support.ps1
```

| Runtime | Actual result |
|---|---|
| PowerShell Core 7.7.0 / .NET 11.0.0 | 18/18 assertions PASS |
| Windows PowerShell 5.1.26100.10068 / CLR 4.0.30319.42000 | 18/18 assertions PASS |

Coverage: secure lowercase hex, relative/absolute/mixed EvidencePath normalization, containment,
clean-tree allowance for the selected evidence only, unrelated dirty-file rejection, HTTP 200,
expected HTTP 409 with body, network failure, missing/empty dump, UTF-16 BOM rejection, valid
SHA-256 and checksum mismatch rejection. PowerShell syntax parsing passed for every C12 `.ps1`.

`New-C12SecureHex` now uses `RandomNumberGenerator.Create().GetBytes(byte[])` and
`BitConverter.ToString(...).Replace('-', '')`, which exists on .NET Framework 4.8 and modern .NET.
HTTP uses `HttpWebRequest`: an HTTP error returns status/body while absence of a response throws a
network error. No `SkipHttpErrorCheck` or `Convert.ToHexString` remains.

## Binary-safe backup/restore and full Windows PowerShell 5.1 run

Command:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\operations\c12\verify-handoff.ps1
```

Machine evidence: `c12-b-operational-verification-r3.json`, source
`73f3d9333ba068938b3b06f557e61089292a4e52`, Docker Server 29.6.1, MySQL 8.4.

| Check | Actual |
|---|---|
| Clean deployment / Flyway | PASS; `1,2,3,4,6,7` |
| Backup | 34,556 bytes; 2,383 ms; no UTF-16 BOM |
| SHA-256 | `ba23e48e2e2b7f01e08fc9f9be662cb21d5cd13c345676c4af003e344f458d0b` |
| Restore + application startup | PASS; 23,862 ms |
| Failure paths | missing DB dump, wrong SHA and invalid SQL restore all rejected |
| Unicode | one `C12 Unicode Đặng` transaction preserved by UTF-8 hex equality |
| Binary/BLOB | NOT APPLICABLE: released schema has no BLOB/BINARY/VARBINARY column |
| Worker recovery | 3 PENDING preserved; drain 295 ms |
| Source management | container `0.0.0.0`; host `127.0.0.1:19120`; unauth Prometheus 401 |
| Reconciliation | healthy COMPLETED/0; discrepancy COMPLETED/1 |
| Idempotency | PASS; transaction count remained 5 |

The helpers create a mode-600 MySQL option file from container environment, run `mysqldump` with
`--result-file`, copy raw bytes with `docker cp`, validate non-empty/no-BOM/SHA-256, and only then
promote the partial host file. Restore verifies SHA again, copies raw bytes into the target container
and imports there. No dump byte passes through a PowerShell text pipeline. Option/dump files are
removed in `finally`; a failed dump cannot overwrite an existing valid backup.

The first Windows PowerShell attempt is preserved as
`c12-b-operational-verification-r2.json`: it correctly failed when PowerShell 5.1 treated normal
redirected Docker stderr as `NativeCommandError`. Commit `73f3d93` captures stderr under Continue
but still gates on the native exit code. The subsequent r3 run passed; no result was rewritten to
hide the failed attempt.

## Root Compose verification

`verify-root-compose.ps1` ran the root `docker-compose.yml` twice: source and isolated restore,
using generated container names and services `mysql`/`app`. Results embedded in r3:

- container management listener `0.0.0.0`; host publish `127.0.0.1:19122`;
- liveness/readiness 200; Prometheus unauthenticated 401 and JWT-authenticated 200;
- root-topology backup 25,496 bytes, SHA-256
  `67d17d27d9fba15fe53004b594ae68af9e85763877bfc9c90328cc0ecdee4109`;
- restore + startup 15,111 ms; users 1/1 and wallets 1/1 before/after;
- all source/restore containers, networks, volumes, option files and dumps removed.

PowerShell 7.7 also ran the same root backup/restore path after `--env-file` propagation was fixed:
PASS, 25,491-byte backup, SHA-256
`f3076c906a0f2a424a6f388c45e6b865677d8ebf245c9674d599caf707199e30`, restore + startup
22,671 ms, 1/1 users and wallets.

The final full PowerShell 7.7 run is preserved as `c12-b-operational-verification-r4.json`, source
`95befdbb153e0d28eda193eddb7bf25467656b25`: mandatory PASS, 34,544-byte application backup,
SHA-256 `f5a12fe6e32ee3b78bfce4c788b1c8bcefed545a1e532aafa9b5ef1959291956`, backup 1,871 ms,
restore + startup 23,718 ms, Unicode preserved, all three failure paths rejected, and host management
binding `127.0.0.1:19120`. Its embedded root-topology run also passed with a 25,491-byte backup,
SHA-256 `3c8034dfc94ef3ad2ea6b6c9e56c0c89fece7f882c4af6c3f25e9777150fe075`, and restore + startup
13,682 ms. Thus full binary backup/restore was executed on both PowerShell 5.1 (r3) and 7.7 (r4).

## Container-name audit

| Classification | Reference | Decision |
|---|---|---|
| A — active but C00-owned benchmark harness | `benchmark/scripts/run-c00.ps1` lines 30,33,62,106,107,137,139,143 | Retained and reported to A; changing baseline harness behavior is outside C12-B. It must not be used with the new root Compose until C00 owner updates/contracts it. |
| B — independently defined container | none | none |
| C — historical evidence | 10 files under `benchmark/evidence/C00-B-redo/**` | Retained verbatim; they describe the old measured environment. |
| D — stale active docs | none after this fix | Root runbook now uses Compose services, not container names. |

No `dw-mysql`/`dw-app` reference exists in active C02/C10 runbooks, README, C12 scripts or deployment
instructions. No benchmark evidence was edited.

## Non-blocking notes retained

- `operations/c12/compose.yml` still maps `APP_SOURCE_FINGERPRINT` to `C12_SOURCE_SHA`; a Git commit
  SHA is not the same semantic as the source-tree fingerprint from `source_provenance.py`. Proposed
  follow-up owner: C00/provenance owner.
- `digitalwallet-system/Dockerfile` still health-checks `/v3/api-docs`. Proposed follow-up owner:
  deployment/observability owner if OpenAPI is disabled. Neither item was changed in this review fix.
