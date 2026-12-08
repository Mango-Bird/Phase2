# C11-B — Harness validation evidence

Executed 2026-12-06 (Asia/Saigon) on the dedicated C11 Compose topology. These three-minute smoke
runs are harness validation only and are not substituted for an official 1,920-second run.

## First attempt — correctly rejected

The first attempt exposed two harness defects and was not marked PASS:

1. The Phase 2 verification query referenced a nonexistent `outbox_events.id`; V3 uses `event_id`.
2. The post-C04 k6 adapter accepted `(token,payload,expected,idempotencyKey)` while `Account` still
   supplied `(token,payload,expected,state)`. Consequently the state literal `transaction` became
   every Payment key for the same actor/operation. MySQL directly showed keys equal to
   `transaction`; raw evidence recorded 364 top-up, 98 transfer and 30 withdraw responses with exact
   `IDEMPOTENCY_KEY_REUSED` semantics.

The fix separates `state` and `idempotencyKey` and corrects verification to V3/V4 schema names and
semantics. Payment code, expected statuses, payloads and workload selection were not changed.

## Smoke r2 — PASS

Source base: `d715aaca10f7b255a83335e36714fcbb5696f590`, with the uncommitted harness candidate fingerprint
recorded by the smoke runner. Official runs are forbidden until the harness is committed and clean.

| Measurement | Actual |
|---|---:|
| HTTP requests | 918 |
| Workload samples/checks | 888 / 888 passed |
| Unexpected failures | 0 |
| p50 / p95 / p99 | 19.937 / 68.493 / 112.694 ms |
| Raw bytes / SHA-256 | 1,575,168 / `997b7cce4553df81f54a7b06912d522bd9fca510825d9dd87ee476619f784100` |
| Wallet coverage | 16 / 16 |
| Ledger mismatch / negative | 0 / 0 |
| Transactions / outbox events | 504 / 504 |
| Missing / orphan events | 0 / 0 |
| PENDING / CLAIMED / DONE / DEAD | 0 / 0 / 504 / 0 |
| Inbox rows / duplicate deliveries | 724 / 0 |
| C10 reconciliation | COMPLETED, 16/16 scanned, 0 findings |

The authenticated Prometheus collector returned actual HTTP, Hikari, outbox backlog/age and worker
metrics. Observed maxima included two active DB-pool connections, zero pool waiters, six pending
events and 0.8195 seconds oldest-pending age. Docker resource samples recorded app memory up to about
456.7 MB and MySQL memory up to about 510.9 MB.

The app logged 61 bounded `outbox_poll_failed ... reason=db_error` warnings while eight worker loops
competed during 504 events. The worker recovered, drained every event and produced no DEAD/duplicate
row. This is retained as an observation for the long campaign, not deleted or reclassified.

Regression validation after the fix: 26 Python harness tests passed, zero failed/error/skipped;
PowerShell parser and `git diff --check` passed.
