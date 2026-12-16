package sa.uet.digitalwallet_system.platform.outbox;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import sa.uet.digitalwallet_system.platform.api.outbox.DeadEventReplayApi;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = {
        "app.jwt.secret=c07-dead-replay-cli-test-secret-0123456789",
        "app.outbox.worker.enabled=false",
        "management.server.port=0"
})
class OutboxDeadReplayCommandIntegrationTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("c07_replay_cli").withUsername("test_user").withPassword("test_password");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired DeadEventReplayApi replayApi;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired ConfigurableApplicationContext context;

    @BeforeEach
    void seed() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM outbox_replay_audit");
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM users");
        jdbc.update("""
                INSERT INTO users(id,username,password_hash,full_name,email,role,created_at) VALUES
                (101,'regular_user','hash','Regular','user@example.com','ROLE_USER',UTC_TIMESTAMP()),
                (999,'ops_admin','hash','Admin','admin@example.com','ROLE_ADMIN',UTC_TIMESTAMP())
                """);
    }

    private OutboxDeadReplayCommand command(UUID eventId, long actorId) {
        return new OutboxDeadReplayCommand(replayApi, jdbc, json, context, eventId, actorId, false);
    }

    private UUID insertEvent(long aggregateId, String status, int attempts) {
        UUID eventId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO outbox_events(
                    event_id, aggregate_type, aggregate_id, event_type, schema_version,
                    payload, status, attempts, next_attempt_at, last_error, created_at, processed_at)
                VALUES (?, 'PAYMENT', ?, 'payment.completed.v1', 1,
                    '{}', ?, ?, UTC_TIMESTAMP(6), ?, UTC_TIMESTAMP(6),
                    CASE WHEN ? IN ('DONE','DEAD') THEN UTC_TIMESTAMP(6) ELSE NULL END)
                """, eventId.toString(), aggregateId, status, attempts,
                "DEAD".equals(status) ? "handler_failed:RuntimeException" : null, status);
        return eventId;
    }

    @Test
    void adminActorReplaysDeadEventAndWritesAudit() {
        UUID eventId = insertEvent(1L, "DEAD", 5);

        Map<String, Object> report = command(eventId, 999L).execute(eventId, 999L);

        assertThat(report).containsEntry("status", "REPLAYED")
                .containsEntry("eventId", eventId.toString())
                .containsEntry("actorId", 999L);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM outbox_events WHERE event_id=?", String.class, eventId.toString()))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject(
                "SELECT attempts FROM outbox_events WHERE event_id=?", Integer.class, eventId.toString()))
                .isZero();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_replay_audit WHERE event_id=? AND actor_id=999 AND previous_attempts=5",
                Long.class, eventId.toString()))
                .isEqualTo(1L);
    }

    @Test
    void nonAdminActorIsDeniedWithoutModifyingOutboxOrAudit() {
        UUID eventId = insertEvent(2L, "DEAD", 5);

        assertThatThrownBy(() -> command(eventId, 101L).execute(eventId, 101L))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM outbox_events WHERE event_id=?", String.class, eventId.toString()))
                .isEqualTo("DEAD");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_replay_audit", Long.class))
                .isZero();
    }

    @Test
    void unknownActorAndNonDeadEventAreRejected() {
        UUID deadEvent = insertEvent(3L, "DEAD", 5);
        assertThatThrownBy(() -> command(deadEvent, 777L).execute(deadEvent, 777L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not exist");

        UUID doneEvent = insertEvent(4L, "DONE", 1);
        assertThatThrownBy(() -> command(doneEvent, 999L).execute(doneEvent, 999L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("only DEAD events");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_replay_audit", Long.class))
                .isZero();
    }
}
