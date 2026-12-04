# C10-B Reconciliation — QA09 evidence

## Scope and environment

- Candidate base: `1ef1afd5c15617d0a588a06c97171a4648f9816b`; branch `feat/c10-b-reconciliation`.
- Executed 2026-12-02 on an isolated Testcontainers MySQL 8.4.13 schema. No local/shared database or C07 worktree/container was used.
- Raw machine-readable dataset/results: [c10-b-qa09-results.json](c10-b-qa09-results.json).
- Command:

```bat
gradlew.bat test --tests sa.uet.digitalwallet_system.reconciliation.* --tests sa.uet.digitalwallet_system.migration.DatabaseMigrationIntegrationTest --tests sa.uet.digitalwallet_system.architecture.ModuleArchitectureTest --tests sa.uet.digitalwallet_system.architecture.ArchitectureRuleProofTest
```

Result: `BUILD SUCCESSFUL` in 1m22s; 36 tests, 36 passed, 0 failures, 0 errors, 0 skipped. Breakdown: reconciliation integration 10, reconciliation unit/contract 2, migration 11, architecture 13.

After the two P2 review fixes, the final candidate backend regression was run with `gradlew.bat clean build --no-daemon --stacktrace`: `BUILD SUCCESSFUL` in 11m40s; **356 tests, 356 passed, 0 failures, 0 errors, 0 skipped**. Production JAR packaging and its security audit are included by the Gradle build. Review-specific evidence is in [c10-b-review-fixes.md](c10-b-review-fixes.md).

## QA09 results

| Scenario | Result | Observed evidence |
|---|---|---|
| A — healthy | PASS | Real `PaymentCommandApi` top-up plus same-key replay produced 1 transaction, 1 outbox event, balance 125, 0 findings. Mixed top-up/withdraw/transfer across 3 wallet statuses and batch size 2 also produced 0 findings. |
| B — wrong balance | PASS | Wallet 10: opening 100, expected 120, actual 127, delta `+7`, exact `BALANCE_MISMATCH`. |
| C — missing history | PASS | After deleting the test-only committed row while retaining balance effect: expected 100, actual 120, delta `+20`, exact wallet detected. |
| D — concurrent Payment | PASS | A real second MySQL transaction committed top-up + wallet update after the reconciliation snapshot was established but before delta aggregation. Running snapshot reported 0 false positives; next run also reported 0 after seeing both sides. No mocked balance/history result was used. |
| E — legacy | PASS | Non-zero openings 100/50/700 matched. Deleting a pre-baseline opening yielded `INSUFFICIENT_DATA`; a provably post-baseline wallet used opening zero and matched. |

Additional gates passed: cutoff/id watermark, keyset pages 1/2/500, finding cap → `PARTIAL`, database/input failure → `FAILED` with zero discrepancies, `BigInteger` intermediate value `27670116110564327421`, metric counters reflect actual persisted findings, and reconciliation left wallet/history rows unchanged.

## Query and migration evidence

V6 adds only the two query-specific indexes `(source_wallet_id,id)` and `(target_wallet_id,id)` plus reconciliation-owned tables. `EXPLAIN FORMAT=JSON` exposed `idx_tx_source_reconcile` and `idx_tx_target_reconcile` as possible indexes for the two effect branches. The aggregation is one UNION/`GROUP BY` per wallet page, not N+1. Migration tests proved fresh V1/V2/V3/V6 application, index column order, repeat safety and existing business-data preservation.

No throughput claim is made by this functional campaign; C00/C11 were intentionally not rerun. The two added transaction indexes have storage/write-amplification cost that A must accept with this candidate.

## Limitations

- Matching corruption of balance and history can evade this internal check.
- Deleted history cannot be reconstructed without an independent source.
- A legacy wallet without a trustworthy opening is insufficient data, not automatically wrong.
- The job reports only; it performs no repair and is not an accounting ledger or bank settlement.
- V4 is still absent on this base. V6 must be rebased and migration/full regression rerun after C07-B merges; this evidence is not A acceptance.
