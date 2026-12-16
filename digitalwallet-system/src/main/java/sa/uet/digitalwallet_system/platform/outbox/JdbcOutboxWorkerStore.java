package sa.uet.digitalwallet_system.platform.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import sa.uet.digitalwallet_system.platform.api.observability.CorrelationIdProvider;
import sa.uet.digitalwallet_system.platform.api.outbox.*;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Component
public class JdbcOutboxWorkerStore {
    private final OutboxWorkerDataSource workerDataSource;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    public JdbcOutboxWorkerStore(OutboxWorkerDataSource workerDataSource) {
        this.workerDataSource = workerDataSource;
        this.jdbc = workerDataSource.jdbc();
    }

    public ClaimBatch claim(int batchSize, Duration lease, int maxAttempts, String owner) {
        return workerDataSource.inNewTransaction(() -> claimInTransaction(batchSize, lease, maxAttempts, owner));
    }

    private ClaimBatch claimInTransaction(int batchSize, Duration lease, int maxAttempts, String owner) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT event_id, status, attempts
                FROM outbox_events
                WHERE (status = 'PENDING' AND attempts < ? AND next_attempt_at <= UTC_TIMESTAMP(6))
                   OR (status = 'CLAIMED' AND lease_until <= UTC_TIMESTAMP(6))
                ORDER BY created_at, event_id
                LIMIT ? FOR UPDATE SKIP LOCKED
                """, maxAttempts, batchSize);
        List<OutboxReservation> reservations = new ArrayList<>();
        int reclaimed = 0;
        int dead = 0;
        for (var row : rows) {
            UUID eventId = UUID.fromString((String) row.get("event_id"));
            String status = (String) row.get("status");
            int attempts = ((Number) row.get("attempts")).intValue();
            if (attempts >= maxAttempts) {
                int changed = jdbc.update("""
                        UPDATE outbox_events SET status='DEAD', lease_until=NULL, claim_token=NULL,
                            claim_owner=NULL, last_error='lease_expired_after_max_attempts', processed_at=UTC_TIMESTAMP(6)
                        WHERE event_id=? AND status='CLAIMED' AND attempts=?
                          AND lease_until<=UTC_TIMESTAMP(6)
                        """, eventId.toString(), attempts);
                dead += changed;
                continue;
            }
            UUID token = UUID.randomUUID();
            int changed = jdbc.update("""
                    UPDATE outbox_events SET status='CLAIMED',
                        lease_until=DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? MICROSECOND),
                        claim_token=?, claim_owner=?
                    WHERE event_id=? AND attempts=? AND (
                        (status='PENDING' AND attempts<? AND next_attempt_at<=UTC_TIMESTAMP(6))
                        OR (status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(6)))
                    """, lease.toNanos() / 1_000, token.toString(), owner, eventId.toString(), attempts, maxAttempts);
            if (changed == 0) continue;
            if (changed != 1) throw new IllegalStateException("outbox claim update changed multiple rows");
            if ("CLAIMED".equals(status)) reclaimed++;
            reservations.add(new OutboxReservation(eventId, token, attempts + 1));
        }
        return new ClaimBatch(reservations, reclaimed, dead);
    }

    public Optional<OutboxClaim> activate(OutboxReservation reservation, Duration lease, int maxAttempts) {
        return workerDataSource.inNewTransaction(() -> activateInTransaction(reservation, lease, maxAttempts));
    }

    private Optional<OutboxClaim> activateInTransaction(OutboxReservation reservation, Duration lease, int maxAttempts) {
        int changed = jdbc.update("""
                UPDATE outbox_events SET attempts=attempts+1,
                    lease_until=DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? MICROSECOND), last_error=NULL
                WHERE event_id=? AND status='CLAIMED' AND claim_token=?
                  AND lease_until>UTC_TIMESTAMP(6) AND attempts=? AND attempts<?
                """, lease.toNanos() / 1_000, reservation.eventId().toString(),
                reservation.token().toString(), reservation.nextAttempt() - 1, maxAttempts);
        if (changed == 0) return Optional.empty();
        if (changed != 1) throw new IllegalStateException("outbox activation changed multiple rows");
        return Optional.of(new OutboxClaim(reservation.eventId(), reservation.token(), reservation.nextAttempt()));
    }

    public boolean process(OutboxClaim claim, Map<String, EventHandlerPort> handlers,
                           CorrelationIdProvider correlationIds) {
        return Boolean.TRUE.equals(workerDataSource.inNewTransaction(
                () -> processInTransaction(claim, handlers, correlationIds)));
    }

    private boolean processInTransaction(OutboxClaim claim, Map<String, EventHandlerPort> handlers,
                                         CorrelationIdProvider correlationIds) {
        List<EventEnvelope> rows = jdbc.query("""
                SELECT * FROM outbox_events
                WHERE event_id=? AND status='CLAIMED' AND claim_token=?
                  AND attempts=?
                FOR UPDATE
                """, (result, index) -> envelope(result), claim.eventId().toString(),
                claim.token().toString(), claim.attempt());
        if (rows.isEmpty()) return false;
        EventEnvelope envelope = rows.getFirst();
        EventHandlerPort handler = handlers.get(envelope.eventType());
        if (handler == null) throw new IllegalArgumentException("unsupported outbox event type");
        String correlation = envelope.payload().path("correlationId").asText(null);
        try (CorrelationIdProvider.Scope ignored = correlationIds.install(correlation)) {
            handler.handle(envelope);
            int changed = jdbc.update("""
                    UPDATE outbox_events SET status='DONE', lease_until=NULL, claim_token=NULL,
                        claim_owner=NULL, last_error=NULL, processed_at=UTC_TIMESTAMP(6)
                    WHERE event_id=? AND status='CLAIMED' AND claim_token=? AND attempts=?
                    """, claim.eventId().toString(), claim.token().toString(), claim.attempt());
            if (changed != 1) throw new IllegalStateException("stale outbox claim cannot complete");
        }
        return true;
    }

    public FailureTransition fail(OutboxClaim claim, int maxAttempts, Duration delay, String safeError) {
        return workerDataSource.inNewTransaction(() -> failInTransaction(claim, maxAttempts, delay, safeError));
    }

    private FailureTransition failInTransaction(OutboxClaim claim, int maxAttempts, Duration delay, String safeError) {
        List<Integer> attempts = jdbc.query("""
                SELECT attempts FROM outbox_events
                WHERE event_id=? AND status='CLAIMED' AND claim_token=? AND attempts=? FOR UPDATE
                """, (result, index) -> result.getInt(1), claim.eventId().toString(),
                claim.token().toString(), claim.attempt());
        if (attempts.isEmpty()) return FailureTransition.STALE;
        if (attempts.getFirst() >= maxAttempts) {
            jdbc.update("""
                    UPDATE outbox_events SET status='DEAD', lease_until=NULL, claim_token=NULL,
                        claim_owner=NULL, last_error=?, processed_at=UTC_TIMESTAMP(6)
                    WHERE event_id=? AND claim_token=?
                    """, safeError, claim.eventId().toString(), claim.token().toString());
            return FailureTransition.DEAD;
        }
        jdbc.update("""
                UPDATE outbox_events SET status='PENDING', next_attempt_at=DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? MICROSECOND),
                    lease_until=NULL, claim_token=NULL, claim_owner=NULL, last_error=?, processed_at=NULL
                WHERE event_id=? AND claim_token=?
                """, delay.toNanos() / 1_000, safeError, claim.eventId().toString(), claim.token().toString());
        return FailureTransition.RETRY_SCHEDULED;
    }

    private EventEnvelope envelope(ResultSet row) throws java.sql.SQLException {
        try {
            return new EventEnvelope(UUID.fromString(row.getString("event_id")), row.getString("aggregate_type"),
                    row.getLong("aggregate_id"), row.getString("event_type"), row.getInt("schema_version"),
                    json.readTree(row.getString("payload")), OutboxStatus.valueOf(row.getString("status")),
                    row.getInt("attempts"), instant(row, "next_attempt_at"), instant(row, "lease_until"),
                    uuid(row.getString("claim_token")), row.getString("claim_owner"), row.getString("last_error"),
                    instant(row, "created_at"), instant(row, "processed_at"));
        } catch (java.io.IOException failure) {
            throw new java.sql.SQLException("invalid outbox JSON payload", failure);
        }
    }

    private static Instant instant(ResultSet row, String column) throws java.sql.SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
    private static UUID uuid(String value) { return value == null ? null : UUID.fromString(value); }
}
