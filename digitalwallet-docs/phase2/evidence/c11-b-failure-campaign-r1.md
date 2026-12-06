# C11-B — Failure campaign r1

Executed 2026-12-06 (Asia/Saigon) against integrated source
`4995b958bc6b5d244746e27b188e5cc6b3902cd3` (base `d715aac`). All database scenarios used real
Testcontainers MySQL 8.4.13 and production classes; no mock replaces concurrency/persistence proof.

## Results

| Run | Tests | PASS / FAIL / ERROR / SKIP | Result |
|---|---:|---:|---|
| Targeted combined campaign | 101 | 100 / 1 / 0 / 0 | FAIL |
| QA05 isolated repeat | 1 | 1 / 0 / 0 / 0 | PASS |
| Full backend independent run | 371 | 371 / 0 / 0 / 0 | PASS |

The combined targeted run is retained, not discarded. Its sole failure was QA05. Payment operated
for 328,929 ms with 15,000/15,000 successful payments and zero request failure, but recovery reached
only 3,395 DONE after 120,069 ms (11,605 PENDING), 28.28 events/s. This failed the locked `<120s`
SLA and correctly made the campaign non-zero.

The same production QA05 component/configuration was then rerun alone to determine whether this was
a deterministic implementation regression:

- outage 300,025 ms;
- 15,000 Payment successes, zero failure, backlog exactly 15,000;
- drain 92,015 ms, 163.02 events/s;
- 15,000 DONE, 0 PENDING, 0 CLAIMED, 0 DEAD;
- 22,500 notifications, 0 duplicate.

The independent full backend run confirmed the gate again:

- outage 300,019 ms;
- 15,000 Payment successes, zero failure, backlog exactly 15,000;
- drain 84,018 ms, 178.53 events/s;
- 15,000 DONE, 0 PENDING, 0 CLAIMED, 0 DEAD;
- 22,500 notifications, 0 duplicate.

Therefore QA05 passes twice under isolated/full-suite execution, while the combined targeted
multi-context run demonstrates meaningful test-order/resource interference and remains a known
limitation. No SLA, workload, lease, batch or assertion was changed. C11 reporting must carry both
outcomes; A decides whether the first combined-run variability requires a follow-up performance
finding before acceptance.

## Coverage

The 371-test full suite includes QA01 concurrent duplicates/two instances and replay/restart, QA02
money concurrency, QA03 rollback fault points, C06 atomic outbox, C07 claim/recovery/inbox/QA05/QA06,
architecture positive and negative fixtures, C08 query ownership, C09 security/observability and C10
QA09 reconciliation. JUnit evidence has zero skipped test. Full production JAR packaging and the
security artifact audit are included by `clean build`.

Machine-readable evidence:

- `benchmark/evidence/C11-B/failure-campaign/targeted-summary.json`
- `benchmark/evidence/C11-B/qa05-repeat-01/summary.json`
- `benchmark/evidence/C11-B/full-backend-01/summary.json`

Verbose local logs are excluded from Git and belong in the C11 evidence artifact; they contain no
credentials but include high-volume correlation/event identifiers.
