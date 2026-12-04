# C10-B — Evidence for two P2 review fixes

## Finding 1 — non-web command mapper

Root cause reproduced on 2026-12-02 with Spring Boot 4.0.8 and the exact baseline command from the runbook against isolated MySQL 8.4.13. Runtime dependency inspection showed both Jackson 2.21.5 and Jackson 3.1.5. Boot supplies a `tools.jackson.databind.ObjectMapper` (Jackson 3), but the command requested `com.fasterxml.jackson.databind.ObjectMapper` (Jackson 2). Context startup failed before the runner with:

```text
No qualifying bean of type 'com.fasterxml.jackson.databind.ObjectMapper' available
Process ... finished with non-zero exit value 1
```

The command now injects Boot's Jackson 3 mapper. No dependency, Jackson 2 bean, or global mapper configuration was added. Running the same command after the fix returned exit 0 and valid JSON:

```json
{"baselineId":"11111111-1111-1111-1111-111111111111","cutoffTransactionId":0,"walletCount":0,"capturedAt":"2026-12-02T10:11:33.982931500Z"}
```

The subsequent non-web run command restarted the application, read the baseline, persisted a completed report, returned exit 0, and emitted ISO-8601 timestamps plus exact integer counts. A run against a nonexistent baseline emits `status=FAILED` JSON and returns non-zero. Forked-JVM smoke tests verify UTC and `Asia/Ho_Chi_Minh`, real production command wiring, no web server, valid JSON, baseline/run execution, restart behavior and exit codes.

## Finding 2 — timezone-dependent baseline membership

The old classifier compared `WalletBalanceRow.createdAt` read through JDBC with the baseline `Instant`. A forked production onboarding JVM using `-Duser.timezone=Asia/Ho_Chi_Minh`, MySQL `DATETIME`, Hibernate `hibernate.jdbc.time_zone=UTC`, and the reconciliation JDBC read reproduced the defect: the wallet was committed after baseline capture, but the value used by the old JDBC comparison was before `capturedAt`.

The fix does not offset timestamps and does not use an AUTO_INCREMENT watermark. During baseline capture, `reconciliation_baseline_wallets` records every wallet visible in the same `REPEATABLE_READ` snapshot as openings. Classification is now:

- membership + opening: reconcile from captured opening;
- membership without opening: `INSUFFICIENT_DATA`;
- no membership: wallet committed after the baseline snapshot, opening zero.

Membership and opening rows are written in the baseline transaction. This remains correct when onboarding commits at the boundary, including an ID allocated independently of commit order. Payment writers still must be stopped/drained so balance and transaction cutoff form a trustworthy opening; onboarding does not need an ID/timestamp assumption.

## Regression evidence

`ReconciliationCommandSmokeIntegrationTest` launches real Spring Boot processes for UTC and UTC+7. For each timezone it:

1. creates a non-zero legacy wallet through production onboarding;
2. captures baseline through the production non-web command;
3. creates two post-baseline wallets through production onboarding;
4. top-ups one with the production Payment API;
5. restarts and runs the production reconciliation command;
6. verifies 3 matches, expected/actual 0 and 25 with no findings;
7. deletes only the legacy opening and verifies its retained membership produces `INSUFFICIENT_DATA`;
8. verifies valid JSON and process exit behavior.

`ReconciliationIntegrationTest` additionally pauses baseline capture after the MySQL snapshot is established, commits onboarding in another transaction, completes capture, performs a production top-up, and observes no false positive. Existing concurrent Payment snapshot, QA09 discrepancy, precision, bounded partial, metrics and no-money-mutation cases remain covered.

Exact targeted commands:

```bat
gradlew.bat test --tests sa.uet.digitalwallet_system.reconciliation.ReconciliationCommandSmokeIntegrationTest
gradlew.bat test --tests sa.uet.digitalwallet_system.reconciliation.ReconciliationIntegrationTest
```

Both passed before the final full regression. This candidate remains **CHƯA NGHIỆM THU** until A reviews it; C07-B/V4 remains a merge-order blocker.

The combined targeted campaign (commands, UTC/UTC+7, migration, architecture, management observability and application context) completed in 4m57s: **46 passed, 0 failures, 0 errors, 0 skipped**. Machine-readable results: [c10-b-review-fixes-results.json](c10-b-review-fixes-results.json).

Final full regression command `gradlew.bat clean build --no-daemon --stacktrace` completed in 11m40s: `BUILD SUCCESSFUL`; **356 passed, 0 failures, 0 errors, 0 skipped**. It includes QA09, concurrent Payment, migration, architecture, web context, production artifact/security audit and both new review regressions.
