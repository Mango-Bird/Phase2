package sa.uet.digitalwallet_system.platform.outbox;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import sa.uet.digitalwallet_system.platform.api.outbox.DeadEventReplayApi;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Opt-in, process-level operations command for authorized single-event DEAD outbox replay.
 * Resolves the actor's actual role from the users table so Spring Security's @PreAuthorize
 * enforces ROLE_ADMIN without trusting a CLI flag. No public HTTP endpoint is exposed.
 */
@Component
@ConditionalOnProperty(name = "app.outbox.replay.event-id")
class OutboxDeadReplayCommand implements ApplicationRunner {
    private final DeadEventReplayApi replayApi;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ConfigurableApplicationContext context;
    private final UUID eventId;
    private final long actorId;
    private final boolean closeContext;

    OutboxDeadReplayCommand(
            DeadEventReplayApi replayApi,
            JdbcTemplate jdbc,
            ObjectMapper json,
            ConfigurableApplicationContext context,
            @Value("${app.outbox.replay.event-id}") UUID eventId,
            @Value("${app.outbox.replay.actor-id}") long actorId,
            @Value("${app.outbox.replay.close-context:true}") boolean closeContext) {
        this.replayApi = replayApi;
        this.jdbc = jdbc;
        this.json = json;
        this.context = context;
        this.eventId = eventId;
        this.actorId = actorId;
        this.closeContext = closeContext;
    }

    @Override
    public void run(ApplicationArguments ignored) throws Exception {
        Map<String, Object> report = execute(eventId, actorId);
        System.out.println(json.writeValueAsString(report));
        if (closeContext) {
            context.close();
        }
    }

    Map<String, Object> execute(UUID targetEventId, long targetActorId) {
        if (targetEventId == null) {
            throw new IllegalArgumentException("app.outbox.replay.event-id is required");
        }
        if (targetActorId <= 0) {
            throw new IllegalArgumentException("app.outbox.replay.actor-id must be positive");
        }
        List<String> roles = jdbc.query(
                "SELECT role FROM users WHERE id = ?",
                (rs, idx) -> rs.getString("role"),
                targetActorId);
        if (roles.isEmpty() || roles.getFirst() == null || roles.getFirst().isBlank()) {
            throw new IllegalArgumentException("replay actor does not exist: " + targetActorId);
        }
        String role = roles.getFirst().trim();
        var auth = new UsernamePasswordAuthenticationToken(
                targetActorId, "cli-replay", List.of(new SimpleGrantedAuthority(role)));
        SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            replayApi.replay(targetEventId);
        } finally {
            SecurityContextHolder.clearContext();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "REPLAYED");
        result.put("eventId", targetEventId.toString());
        result.put("actorId", targetActorId);
        return result;
    }
}
