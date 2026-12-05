package sa.uet.digitalwallet_system.platform.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import sa.uet.digitalwallet_system.DigitalwalletSystemApplication;
import sa.uet.digitalwallet_system.platform.api.events.*;
import sa.uet.digitalwallet_system.platform.observability.OutboxWorkerMonitor;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class TwoApplicationWorkerIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("c07_two_apps").withUsername("test_user").withPassword("test_password");
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test
    void twoRealApplicationContextsShareMysqlAndSurvivingInstanceDrainsWithoutDuplicates() throws Exception {
        try (ConfigurableApplicationContext first = application("instance-a");
             ConfigurableApplicationContext second = application("instance-b")) {
            JdbcTemplate jdbc = first.getBean(JdbcTemplate.class);
            jdbc.update("""
                    INSERT INTO users(id,username,password_hash,full_name,email,role,created_at)
                    VALUES (707,'c07-recipient','hash','Recipient','recipient@example.com','ROLE_USER',UTC_TIMESTAMP())
                    """);
            for (int index = 0; index < 120; index++) insert(jdbc, index);

            awaitAtLeast(jdbc, "SELECT COUNT(*) FROM outbox_events WHERE status='DONE'", 10, 15);
            assertThat(first.getBean(OutboxWorkerMonitor.class).health().getStatus())
                    .isEqualTo(org.springframework.boot.health.contributor.Status.UP);
            MeterRegistry firstRegistry = first.getBean(MeterRegistry.class);
            first.close();
            double firstDone = firstRegistry.get("digitalwallet.outbox.worker.events")
                    .tag("result", "done").counter().count();
            jdbc = second.getBean(JdbcTemplate.class);
            awaitAtLeast(jdbc, "SELECT COUNT(*) FROM outbox_events WHERE status='DONE'", 120, 30);
            assertThat(second.getBean(OutboxWorkerMonitor.class).health().getStatus())
                    .isEqualTo(org.springframework.boot.health.contributor.Status.UP);
            double secondDone = second.getBean(MeterRegistry.class).get("digitalwallet.outbox.worker.events")
                    .tag("result", "done").counter().count();

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications", Long.class)).isEqualTo(120);
            assertThat(firstDone + secondDone).isEqualTo(120);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM (
                        SELECT event_id,recipient_id,channel,COUNT(*) copies FROM notifications
                        GROUP BY event_id,recipient_id,channel HAVING copies>1
                    ) duplicates
                    """, Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE status IN ('PENDING','CLAIMED')", Long.class)).isZero();
        }
    }

    private ConfigurableApplicationContext application(String owner) {
        return new SpringApplicationBuilder(DigitalwalletSystemApplication.class)
                .web(WebApplicationType.SERVLET)
                .run(
                        "--server.port=0", "--management.server.port=0", "--spring.main.banner-mode=off",
                        "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                        "--spring.datasource.username=" + MYSQL.getUsername(),
                        "--spring.datasource.password=" + MYSQL.getPassword(),
                        "--app.jwt.secret=c07-two-application-integration-secret-0123456789",
                        "--app.outbox.worker.enabled=true", "--app.outbox.worker.owner=" + owner,
                        "--app.outbox.worker.concurrency=1",
                        "--app.outbox.worker.poll-interval=100ms", "--app.outbox.worker.batch-size=10",
                        "--app.outbox.worker.lease=2s", "--app.outbox.worker.retry-jitter-max=0ms");
    }

    private static void insert(JdbcTemplate jdbc, int index) throws Exception {
        PaymentCompletedV1 event = PaymentCompletedV1.create(UUID.randomUUID(), 70_000 + index,
                UUID.randomUUID(), PaymentEventType.TOPUP, 100, null, null, 707L, 707L,
                Instant.now(), UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO outbox_events(event_id,aggregate_type,aggregate_id,event_type,schema_version,payload,
                    status,attempts,next_attempt_at,created_at)
                VALUES (?,'PAYMENT',?,?,?,CAST(? AS JSON),'PENDING',0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, event.eventId().toString(), event.transactionId(), event.eventType(), event.schemaVersion(), JSON.writeValueAsString(event));
    }

    private static void awaitAtLeast(JdbcTemplate jdbc, String sql, long expected, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (jdbc.queryForObject(sql, Long.class) < expected && System.nanoTime() < deadline) Thread.sleep(50);
        assertThat(jdbc.queryForObject(sql, Long.class)).isGreaterThanOrEqualTo(expected);
    }
}
