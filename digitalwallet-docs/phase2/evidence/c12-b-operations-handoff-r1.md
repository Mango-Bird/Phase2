# C12-B operational verification evidence r1

Run: `2026-12-08T13:47:45Z`–`13:49:47Z` (Asia/Saigon date 2026-12-08).  
Base/source at run: `55132039df442328b46f0eaf4b566223bfe0a513`.  
Docker Server `29.6.1`, MySQL `8.4`, source image `phase2-c12-app:<source SHA>`.  
Machine record: `c12-b-operational-verification-r1.json`.

Command: `./operations/c12/verify-handoff.ps1`. It used isolated source/restore volumes and loopback
ports, generated ephemeral secrets, and removed its dump, containers, network and volumes in
`finally`. No production or benchmark resource was touched.

| Gate | Actual result |
|---|---|
| Clean deployment | PASS |
| Flyway | PASS; versions `1,2,3,4,6,7` |
| Worker outage/recovery | PASS; 1 committed PENDING, drained in 246 ms |
| Management monitoring | PASS |
| Backup | PASS; 34,533 bytes; 276 ms |
| Backup SHA-256 | `2fba7c65260ef4991a9933c0685f40af5213d3f2fb9969fb5ea5933016949e1e` |
| Restore + application startup | PASS; 26,365 ms |
| Post-restore smoke | PASS |
| Idempotent replay | PASS; transaction count remained 5 |
| Reconciliation | healthy COMPLETED/0; seeded discrepancy COMPLETED/1 |

Before and after restore matched exactly: users 2, wallets 2, linked banks 2, transactions 5,
transaction amount sum 1,675, wallet balance sum 1,475, idempotency 5, outbox 5 (DONE 5, DEAD 0),
notifications 6, duplicate notifications 0, baselines 1, runs 1 and findings 0.

The DEAD replay integration gate ran separately against real MySQL:

```text
OutboxWorkerInboxIntegrationTest
  .poisonMovesToDeadDoesNotBlockValidEventAndConcurrentAdminReplayIsAuditedOnce
BUILD SUCCESSFUL in 2m 3s
```

It covers authorization, concurrent single-winner replay, audit/state transition and inbox dedup.
Production replay remains operationally BLOCKED because no approved CLI/HTTP adapter exists.

Repository policy checks on the documentation head:

- benchmark evidence gates: **45/45 PASS**;
- backend `clean build`: **371/371 PASS**, 0 failure, 0 error, 0 skipped across 54 JUnit XML
  reports; `BUILD SUCCESSFUL in 17m 26s`;
- Compose render, relative Markdown links and `git diff --check`: PASS.

These durations are observations for a tiny local fixture, not RPO/RTO guarantees. Earlier failed
harness attempts exposed and fixed only C12 script issues (baseline-report assertion and restore DB
readiness); each attempt cleaned its own resources and the final complete run is the evidence above.

