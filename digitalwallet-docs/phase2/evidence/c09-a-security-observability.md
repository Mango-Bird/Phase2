# C09-A verification

01/12/2026. Base main `ac75c95`. Java 21, Gradle 9.8.1, MySQL 8.4 Testcontainers; synthetic users/keys/markers. Không chạy trên DB người dùng và không đổi runtime secret của người dùng. Head/run URLs ở PR body.

## Lệnh

```powershell
cd D:\SAUETDigitalWallet\digitalwallet-system
.\gradlew.bat test --tests '*PaymentSecurityObservabilityIntegrationTest' --tests '*SafeExceptionDiagnosticTest' --tests '*JwtConfigurationStartupTest' --no-daemon
.\gradlew.bat build --no-daemon
.\gradlew.bat test --tests '*JwtConfigurationStartupTest' --tests '*ProductionArtifactSecurityTest' --tests '*SafeExceptionDiagnosticTest' --tests '*JwtRoundTripTest' --tests '*MoneyConcurrencyIntegrationTest.threeOptimisticAttemptsAreBoundedAndDoNotLeaveWrites' --tests '*MoneyConcurrencyIntegrationTest.actualMysqlDeadlockRetriesOnlyAfterTheVictimTransactionRollsBack' --no-daemon
cd D:\SAUETDigitalWallet
& 'C:/Users/Admin/miniconda3/python.exe' -m unittest discover -s benchmark/tests -p 'test_*.py'
```

## Evidence map

- PaymentSecurityObservabilityIntegrationTest uses real HTTP, transaction proxies, JPA/JDBC and MySQL. 500 fault includes private SQL/password/token markers; body/logs omit markers and original Throwable while preserving causal frames and matching header/body/MDC correlation. Money/key/history/event rollback.
- Optimistic failure after actual receipt COMPLETED write triggers rollback/retry. Metrics deltas are checked (attempt/conflict/retry/fresh commit/replay/event commit), event log occurs once and matches persisted eventId/reference/correlation. Replay gets a new request correlation but stored response/payload unchanged.
- Observation-port faults in signals and afterCommit do not change 200 or one committed money/history/key/event effect.
- Existing C05 real MySQL 1213 and three-attempt exhaustion tests now also check exact metric deltas and absence of committed-event signals for rollbacks.
- Real JWT cases cover expiry, signature, malformed token, missing/malformed/nonpositive subject; invalid correlation header becomes generated UUID. Ownership uses an actual other-user payment and attempts foreign reference/bank, client walletId and actor spoof.
- Framework route/method/access/argument errors verify 404/405 + Allow/403/400 and same trace ID, with no raw internal messages.
- SafeExceptionDiagnosticTest verifies suppressed/message/path exclusion, causal frames, cycles/depth/size bounds and SQLState/vendor-only diagnostics.
- Startup tests retain production fail-fast and add dev external-only configuration. ProductionArtifactSecurityTest audits BOOT-INF/classes from Gradle bootJar: exact external-only config, known nonproduction signing markers absent, no test classes. Assertions report booleans/entry names, not secret contents. Gradle test depends on bootJar and tracks it as an input to prevent stale artifact audits.

## Status

- Initial HTTP security/telemetry + startup/diagnostics: **12/12 PASS**, zero failures/errors/skips.
- Full local business regression: **337 tests, 0 failures, 0 errors, 0 skipped**, BUILD SUCCESSFUL.
- After removing the packaged dev fallback and adding the artifact/profile tests, targeted rerun: **12/12 PASS**, zero failures/errors/skips. This rebuilt bootJar and passed the exact-artifact guard; includes startup (4), artifact (1), safe diagnostics (3), JWT round-trip/context (2), real MySQL deadlock and exhaustion metric checks (2).
- No further business logic changed after full regression; final CI must include the two new profile/artifact tests: **339 expected**. Required head/run/artifact results recorded in PR body after completion.
- Harness **18/18 PASS**. No throughput/latency benchmark claim.

## PR #16 review correction — Hibernate 7 JDBC logging

The reviewed class-name SqlExceptionHelper OFF setting did not disable Hibernate 7 subsystem loggers. Added explicit OFF defaults for `org.hibernate.orm.jdbc.error` and `org.hibernate.orm.jdbc.warn`.

Regression `realJpaMysqlConstraintMessageIsSuppressedByHibernate7LoggerDefaults` persists duplicate synthetic reference values through the real JPA EntityManager inside the Payment transaction. It checks actual MySQL error 1062 / SQLState 23000 and confirms the raw JDBC message contains the private marker. A positive control enables both categories and proves the actual Hibernate dependency logs the marker; restoring application defaults removes it from captured root/application logs and the HTTP response. Sanitized diagnostics retain state/vendor code, HTTP trace stays correlated, and both attempts roll back money/history/receipt/outbox. Test restores logger levels/appenders in finally.

Final review-head CI expected **340 tests** (one new regression); see PR body for exact head/run evidence.

Local review regression: `gradlew.bat test --tests '*PaymentSecurityObservabilityIntegrationTest' --no-daemon` — **8/8 PASS**, 0 failures/errors/skips.
