# C12-B Operations Handoff Runbook

This is the executable handoff index. Commands are PowerShell unless stated otherwise. Never put
secrets in Git or a ticket; use the deployment secret store. Never expose port 9091 through public
ingress.

## 1. Prerequisites and clean deployment

- JDK 21 for local Gradle; wrapper Gradle 9.8.1; Docker Engine/Compose; MySQL 8.4 image.
- Verify `git rev-parse HEAD`, a clean tree, Docker capacity, backup destination and that no official
  benchmark shares the host.
- Copy `.env.example` to `.env`. Generate a unique JWT HMAC secret with at least 32 random bytes
  (the example requires at least 64 hex characters). Replace all database passwords. Never use a
  dev/test JWT secret in production.
- Direct host execution uses `MANAGEMENT_SERVER_ADDRESS=127.0.0.1`. Root Docker Compose deliberately
  overrides it to `0.0.0.0` **inside the app container**, because a listener bound to container
  loopback is unreachable through Docker port publishing. The host mapping remains
  `127.0.0.1:${MANAGEMENT_HOST_PORT}:9091`; never change its host IP to `0.0.0.0`/`::` or route it
  through public ingress. Other containers on the same private Compose network can reach port 9091,
  so network membership is also an access boundary.

```powershell
Copy-Item .env.example .env
# edit .env using the approved secret source
docker compose config --quiet
docker compose up -d --build --wait
docker compose ps
Invoke-WebRequest http://127.0.0.1:9091/actuator/health/liveness
Invoke-WebRequest http://127.0.0.1:9091/actuator/health/readiness
```

Liveness/readiness are public only on the private management listener. Prometheus and detailed
worker health require authentication. Smoke-test register/login, wallet, linked bank, top-up,
transfer, history and notification using the exact flow automated by `operations/c12/verify-handoff.ps1`.
Shutdown gracefully with `docker compose stop app`, wait for exit, then stop DB; restart DB healthy
before app. Do not kill MySQL during a backup.

Production worker settings are the exact values in C12 contract. Enable them on exactly one app
instance; other API replicas keep `APP_OUTBOX_WORKER_ENABLED=false`. Scheduler is
`scheduleWithFixedDelay`, not continuous polling. Pool size is 10. The metrics collector uses its
own one-connection pool and 5 s/1.5 s/15 s collection/deadline/freshness policy.

## 2. Database migration

Before any rollout, stop writers, create and restore-test an encrypted backup, record legacy timezone,
and read:

```sql
SELECT VERSION(), @@global.time_zone, @@session.time_zone, @@system_time_zone;
SELECT installed_rank,version,description,type,checksum,installed_on,success
FROM flyway_schema_history ORDER BY installed_rank;
```

Supported paths:

- Empty MySQL 8.4: normal startup applies V1,V2,V3,V4,V6,V7.
- Verified populated Phase 1 without history: follow `c02-b-database-migration.md`; the baseline tool
  requires backup/timezone attestations and records V1 only after full schema verification.
- History has V4 and V6 SUCCESS: strict startup; guarded V7 is a no-op after validation.
- Historical main has V6 SUCCESS but missing V4: only the application migration strategy with its
  exact-history guard may roll forward using V7. V4 must be the sole ignored migration.

Stop if any checksum differs, a failed/missing unexpected version exists, history is edited, V4 is
not the sole ignored migration, only one V7 table exists, schema validation fails, backup cannot be
restored, or legacy timezone is unknown. Never `repair`, delete history, baseline again, enable
out-of-order, edit an applied migration or drop the database. After migration confirm versions
`1,2,3,4,6,7`, `ddl-auto=validate`, restart once with worker disabled, compare business counts/sums,
then enable the approved worker topology.

## 3. Backup and restore

Use a restricted backup account and a protected destination. The commands below are for the **root
deployment Compose topology** (`docker-compose.yml`, services `mysql`/`app`), run from repository
root. They are different from the isolated test topology in `operations/c12/compose.yml`
(`source-db`/`restored-db`). The deployment must already have been started with an approved project
name and protected `.env`; `MYSQL_DATABASE`, `MYSQL_USER` and `MYSQL_PASSWORD` in that environment
identify the configured database and non-interactive client credential.

```powershell
# Working directory: repository root. The destination must be outside Git on protected storage.
$compose = (Resolve-Path .\docker-compose.yml).Path
$project = 'phase2-prod' # exact project name used by the deployment
$backup = 'D:\protected-backups\phase2-before-rollout.sql'

# The script refuses to overwrite an existing file. It creates a mode-600 MySQL option file only
# inside the DB container, runs mysqldump --result-file, then uses docker cp without text decoding.
$info = .\operations\c12\backup-compose-mysql.ps1 `
  -ComposeFile $compose -Project $project -Service mysql -OutputPath $backup `
  -EnvironmentFile (Resolve-Path .\.env).Path
if (-not (Test-Path -LiteralPath $backup)) { throw 'Backup failed' }
Get-FileHash -LiteralPath $backup -Algorithm SHA256
Get-Item -LiteralPath $backup | Select-Object Length

# Restore only to an isolated project/database using a separate protected environment file.
$restoreEnv = 'D:\protected-secrets\phase2-restore.env'
$env:COMPOSE_ENV_FILE = $restoreEnv
docker compose --env-file $restoreEnv -p phase2-restore -f $compose up -d --wait mysql
if ($LASTEXITCODE -ne 0) { throw 'Restore MySQL did not become healthy' }
.\operations\c12\restore-compose-mysql.ps1 `
  -ComposeFile $compose -Project phase2-restore -Service mysql `
  -BackupPath $backup -ExpectedSha256 $info.Sha256 -EnvironmentFile $restoreEnv
docker compose --env-file $restoreEnv -p phase2-restore -f $compose up -d --wait app
```

The helper keeps all required flags: `--single-transaction --routines --triggers --events --hex-blob
--no-tablespaces`. It never passes a password on the host command line, never uses an interactive
prompt and never sends dump bytes through PowerShell redirection/`Get-Content`/`Set-Content`.
It verifies native exit codes, non-empty output, absence of a UTF-16 BOM and SHA-256 before promoting
the partial file. Restore rechecks SHA-256, copies raw bytes into the target container and imports
there. A failed new dump cannot overwrite an existing valid backup.

After target startup require Flyway/Hibernate validation, liveness/readiness and application smoke.
Compare `operations/c12/snapshot.sql` before/after, then check login, wallet balances, history,
notification inbox, outbox, reconciliation rows and exact idempotency replay. Transaction count and
money must not change. Run healthy reconciliation. Stop and remove only the isolated restore project
after evidence is retained; delete local dump according to approved retention, never commit it.
Observed fixture size and times are evidence, not production RPO/RTO.

## 4. Worker recovery and DEAD events

| Symptom | Distinguish/diagnose | Safe action and verification |
|---|---|---|
| Worker stopped/unhealthy | API readiness/DB healthy; worker health, `worker.up`, last success age | restart only worker-enabled instance; pending must drain, no DEAD/duplicates |
| Backlog/oldest age rises | pending/claimed/dead gauges, worker polls/events, DB locks, Hikari active/pending | stop scaling blindly; verify DB capacity and approved topology; escalate if drain misses QA05 |
| Payment DB unavailable | readiness and API writes fail, Hikari pending/DB errors | restore DB first; do not treat as worker-only outage |
| Pool exhausted/contention | Hikari pending, MySQL locks, slow statements | stop load source, preserve diagnostics; do not increase pool/concurrency without campaign |
| Crash | identify before/after activation | unactivated reservation keeps attempts; activated work consumes attempt; wait for fenced lease reclaim |
| DEAD/poison | inspect event type, attempts and sanitized last error | fix cause; single-event authorized replay only; monitor audit/PENDING/DONE/inbox |
| Metrics collector fails | app/DB may remain healthy while gauges stale/NaN | inspect collector logs/private DB path; do not restart Payment solely for scrape failure |

Claim tokens fence stale owners. Never change token/status/attempts by SQL. A stale worker cannot
release, retry or finish a row owned by a newer token. `DeadEventReplayApi` requires `ROLE_ADMIN`,
audits and resets one event atomically. Operators can invoke the opt-in non-web CLI command
`OutboxDeadReplayCommand` (which verifies the actor's actual `ROLE_ADMIN` in `users` via Spring
Security `@PreAuthorize` without exposing any public HTTP endpoint):

```powershell
docker compose run --rm -T --no-deps -e APP_OUTBOX_WORKER_ENABLED=false app `
  --spring.main.web-application-type=none `
  --app.outbox.replay.event-id=<DEAD_EVENT_UUID> `
  --app.outbox.replay.actor-id=<ADMIN_USER_ID>
```

The real-MySQL acceptance tests are:

```powershell
cd digitalwallet-system
.\gradlew.bat test --tests 'sa.uet.digitalwallet_system.platform.outbox.OutboxWorkerInboxIntegrationTest.poisonMovesToDeadDoesNotBlockValidEventAndConcurrentAdminReplayIsAuditedOnce' --tests 'sa.uet.digitalwallet_system.platform.outbox.OutboxDeadReplayCommandIntegrationTest' --no-daemon
```

It verifies denied non-admin access, one winner under concurrent admin replay, audit, valid state
transition and no duplicate inbox. After any replay verify Payment rows/balances are unchanged.

## 5. Reconciliation operations

Use `c10-b-reconciliation.md` verbatim. Baseline is a non-web command and requires Payment admission
stopped plus in-flight writers drained; it records explicit membership, cutoff and opening balances.
`run` may execute with writers. Preserve JSON, exit code, run/finding rows and correlate by `run_id`.
`COMPLETED` means scan complete, not necessarily zero findings; `PARTIAL` hit the cap; `FAILED` exits
nonzero. Investigate `BALANCE_MISMATCH`, `INSUFFICIENT_DATA` and money invariants without editing
wallet/history. The C12 harness verified zero-finding and seeded-discrepancy cases with current
Spring Boot/Jackson. Reconciliation is detection, never automatic repair.

## 6. Monitoring and troubleshooting

Use `/actuator/health/liveness`, `/readiness`, authenticated `/health/worker`, and Prometheus on the
private listener. Correlate `X-Correlation-ID` with MDC `correlationId` and tracing `traceId`; the
filter validates/generates, echoes and clears MDC after each request. Observe HTTP histogram/error,
Hikari active/pending, MySQL CPU/memory/locks, actionable outbox counts/oldest pending age, DEAD,
worker polls/events/up/last-success and reconciliation findings.

C11 observed pool saturation, row-lock contention and host RAM/sampler scheduling pressure during
the final campaign; host stall remains a diagnosis requiring OS/container evidence, not a proven
application cause. Preserve thread/DB/host snapshots and timestamps before restart. Contract has no
new numeric alert thresholds; any proposed threshold requires A review. QA05 passed independently,
but the retained combined campaign failure must not be hidden. QA08 remains FAIL.

## 7. Demo/seed

Run only against an isolated database:

```powershell
.\operations\c12\verify-handoff.ps1
```

The script creates two accounts, wallets and linked-bank records; performs top-up, transfer and
withdraw; checks exact idempotent replay, history and inbox; stops worker, commits an event, restarts
and drains it; captures/runs reconciliation; checks management endpoints; backs up/restores and
repeats smoke/idempotency/reconciliation. Expected final JSON has `mandatoryPassed=true` and empty
`failures`. DEAD replay is the separate C07 test above because no production adapter exists. These
bank operations are simulated and must not be presented as external settlement evidence.
