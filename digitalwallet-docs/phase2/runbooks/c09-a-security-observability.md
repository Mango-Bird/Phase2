# C09-A — operational checks

## Signing material

Production and development both require APP_JWT_SECRET from an external source, at least 32 UTF-8 bytes; use a fresh cryptographically random key per environment. Dev no longer has a packaged shared fallback. Test signing material is supplied only to the Gradle test process. Never reuse a sample/test key, paste real key values in Git/PRs/logs, or enable dev profile on deployments.

The artifact security test is run through Gradle so bootJar is rebuilt and hashed as a test input. It checks both packaged profile resources, known nonproduction key markers and test-class exclusion. It is a current-artifact regression guard, not a general-purpose scanner for every possible secret pattern.

## Error/trace investigation

For a failed client request, use ErrorResponse.traceId = X-Correlation-ID. The ingress accepts/normalizes UUIDs or generates a replacement; supplied correlation IDs are diagnostic positions, not authorization/audit credentials. Error responses keep their shape and status; generic 500 message is always Internal server error.

Search `request_failed traceId=...` for bounded cause types/frames and safe SQLState/vendor code. Raw exception messages/SQL/bind values, headers, request bodies, credentials and suppressed details are intentionally unavailable from application diagnostics. Hibernate 7 JDBC error/warning categories `org.hibernate.orm.jdbc.error` and `org.hibernate.orm.jdbc.warn` must remain OFF: SqlExceptionHelper logs raw JDBC messages through these categories, not just its class-name logger. Do not enable Hibernate SQL/bind/extract or Spring JDBC request-value tracing in production. Framework/library logging outside these defaults must be reviewed before changing verbosity.

Search `payment ... correlationId=...` for attempts/conflicts/retry/replay/commit. Search `payment_event_committed` for eventId/reference/correlation. A committed-event entry is generated only after append transaction commits. Failed/retried transactions do not produce successful-event entries. Replay uses a new transport ID and does not rewrite the original outbox correlation.

Logs remain operational best-effort data; unknown commit outcomes are resolved using the original Idempotency-Key/payload and persisted receipts, not by creating a new payment or treating counters as balance evidence.

## Metrics and private management listener

Read `digitalwallet_payment_events_total{operation,event}` through the existing private/authenticated Prometheus listener. Labels are closed enums; UUIDs/user/wallet/key/description values belong in neither metric tags nor application payment messages. See C09-A-r1 for precise event definitions; rejected excludes requests rejected before facade, and direct posting services can emit event_committed without a facade committed counter.

Use existing HTTP histograms, Hikari metrics, DB readiness, isolated outbox snapshots and worker health from C09-B. This PR does not implement/enable C07 worker or reconciliation metrics for a nonexistent C10 job. Worker disabled/failed must remain separate from application liveness. Keep the default loopback/private binding and avoid routing management endpoints through public ingress.

If observation code fails, investigate static `Payment telemetry unavailable` warnings and missing signals. Do not alter transaction/retry/receipt behavior to make metrics agree. Counter collection and logging do not open DB transactions or call providers. Agent has not changed the user's signing key or production deployment.
