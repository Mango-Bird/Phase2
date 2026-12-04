# C10-B Reconciliation Runbook

## Safety and authorization

The command has no HTTP endpoint. Run it only from an authorized operations host with the same protected database/JWT environment as the application. It is intentionally opt-in and does not run on a schedule. Never run baseline capture while Payment writers can commit. Onboarding may commit concurrently: the consistent snapshot records explicit wallet membership, so wallets committed after that snapshot use opening zero without timestamp or ID-watermark inference.

The intended order remains V4 before V6. Because `main@d2e26cc` released V6 without V4, a target may already contain V6 SUCCESS and no V4. Never enable Flyway out-of-order or edit history to work around it. Stop and use the C07-B guarded V7 roll-forward only after A approves that PROPOSED policy and its preflight confirms V4 is the sole ignored migration.

## 1. Capture one opening baseline

1. Stop admission of Payment requests on every instance.
2. Drain in-flight Payment requests and verify there are none. The flag below attests specifically to this operational condition.
3. Generate and retain one UUID as `BASELINE_ID`.
4. From `digitalwallet-system`, run (Windows CMD):

```bat
set "BASELINE_ID=<uuid>"
set "APP_JWT_SECRET=<deployment-secret>"
set "SPRING_DATASOURCE_URL=jdbc:mysql://localhost:3306/digital_wallet?serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true"
set "SPRING_DATASOURCE_USERNAME=<db-user>"
set "SPRING_DATASOURCE_PASSWORD=<db-password>"
gradlew.bat bootRun --args="--spring.main.web-application-type=none --app.reconciliation.command=baseline --app.reconciliation.baseline-id=%BASELINE_ID% --app.reconciliation.writers-drained=true --app.reconciliation.batch-size=500"
```

The process starts without a web server, prints one JSON `BaselineReport`, and exits 0. It is serialized by Spring Boot's Jackson 3 mapper; timestamps remain ISO-8601 UTC strings and monetary values remain exact JSON integers. Confirm `walletCount` against the snapshot membership count and retain `cutoffTransactionId`/`capturedAt`. Resume Payment writers only after the report is successful. A duplicate baseline UUID fails instead of overwriting evidence.

## 2. Run reconciliation

Writers may remain active. From `digitalwallet-system` with the datasource variables above:

```bat
gradlew.bat bootRun --args="--spring.main.web-application-type=none --app.reconciliation.command=run --app.reconciliation.baseline-id=%BASELINE_ID% --app.reconciliation.batch-size=500 --app.reconciliation.max-findings=10000"
```

The result is persisted before JSON is printed. `COMPLETED` means all wallets in one consistent snapshot were scanned. `PARTIAL` means the finding cap was reached; preserve the report and schedule a controlled follow-up with an explicitly reviewed larger cap. `FAILED` is an execution failure, not a money discrepancy, and the command returns a non-zero process exit code after printing the failure JSON.

## 3. Triage

- `BALANCE_MISMATCH`: verify the opening, watermark, committed history and `actual - expected` delta. Do not edit the wallet directly.
- `INSUFFICIENT_DATA`: restore/validate a trusted opening source; do not assume zero.
- `MONEY_INVARIANT`: escalate to A and stop any manual correction until the source and transaction boundary are understood.
- Correlate by `run_id` in logs/report, never by adding it as a Prometheus label.

Preserve the run and finding rows for C12-B. Any repair requires a separate approved incident/change procedure and a fresh reconciliation run; this job has no repair action.
