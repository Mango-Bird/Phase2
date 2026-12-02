package sa.uet.digitalwallet_system.platform.outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import sa.uet.digitalwallet_system.platform.api.outbox.DeadEventReplayApi;

import java.util.UUID;

@Service
public class JdbcDeadEventReplayService implements DeadEventReplayApi {
    private final JdbcTemplate jdbc;
    public JdbcDeadEventReplayService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public void replay(UUID eventId) {
        if (eventId == null) throw new IllegalArgumentException("eventId is required");
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication.getPrincipal() instanceof Long actor) || actor <= 0)
            throw new IllegalStateException("auditable replay requires an authenticated numeric actor");
        var attempts = jdbc.query("SELECT attempts FROM outbox_events WHERE event_id=? AND status='DEAD' FOR UPDATE",
                (result, index) -> result.getInt(1), eventId.toString());
        if (attempts.isEmpty()) throw new IllegalStateException("only DEAD events can be replayed");
        jdbc.update("""
                INSERT INTO outbox_replay_audit(event_id, actor_id, previous_attempts, replayed_at)
                VALUES (?, ?, ?, UTC_TIMESTAMP(6))
                """, eventId.toString(), actor, attempts.getFirst());
        jdbc.update("""
                UPDATE outbox_events SET status='PENDING', attempts=0, next_attempt_at=UTC_TIMESTAMP(6),
                    lease_until=NULL, claim_token=NULL, claim_owner=NULL, last_error=NULL, processed_at=NULL
                WHERE event_id=? AND status='DEAD'
                """, eventId.toString());
    }
}
