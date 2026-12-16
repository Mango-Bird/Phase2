package sa.uet.digitalwallet_system.platform.outbox;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import sa.uet.digitalwallet_system.payment.api.PaymentCommandApi;
import sa.uet.digitalwallet_system.payment.api.PaymentReceipt;
import sa.uet.digitalwallet_system.payment.api.TopupInput;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = {
        "app.jwt.secret=c11-perf-01-outbox-bulkhead-secret-0123456789",
        "app.outbox.worker.enabled=false",
        "app.outbox.worker.max-pool-size=4",
        "spring.datasource.hikari.maximum-pool-size=4",
        "management.server.port=0"
})
class OutboxWorkerBulkheadIntegrationTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("c11_bulkhead").withUsername("test_user").withPassword("test_password");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired DataSource primaryDataSource;
    @Autowired OutboxWorkerDataSource workerDataSource;
    @Autowired JdbcTemplate jdbc;
    @Autowired PaymentCommandApi payments;
    @Autowired OutboxWorker worker;
    @Autowired MeterRegistry meterRegistry;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM outbox_replay_audit");
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM idempotency_requests");
        jdbc.update("DELETE FROM transactions");
        jdbc.update("DELETE FROM linked_bank_accounts");
        jdbc.update("DELETE FROM wallets");
        jdbc.update("DELETE FROM users");
        jdbc.update("""
                INSERT INTO users(id,username,password_hash,full_name,email,role,created_at) VALUES
                (101,'alice','hash','Alice','alice@example.com','ROLE_USER',UTC_TIMESTAMP())
                """);
        jdbc.update("""
                INSERT INTO wallets(id,user_id,wallet_number,balance,status,version,created_at,updated_at) VALUES
                (11,101,'ALICE',1000,'ACTIVE',0,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        jdbc.update("""
                INSERT INTO linked_bank_accounts(id,wallet_id,bank_code,bank_name,account_number_masked,holder_name,status,linked_at) VALUES
                (31,11,'BANK','Bank','******1234','Alice','ACTIVE',UTC_TIMESTAMP())
                """);
    }

    @Test
    void workerPoolIsIsolatedBulkheadWithOwnMetricsAndValidation() {
        assertThat(primaryDataSource).isInstanceOf(HikariDataSource.class);
        HikariDataSource primary = (HikariDataSource) primaryDataSource;
        HikariDataSource workerPool = workerDataSource.pool();

        assertThat(workerPool).isNotSameAs(primary);
        assertThat(workerPool.getPoolName()).isEqualTo(OutboxWorkerDataSource.POOL_NAME);
        assertThat(workerPool.getMaximumPoolSize()).isEqualTo(4);
        assertThat(workerPool.getMinimumIdle()).isZero();
        assertThat(workerPool.getConnectionTimeout()).isEqualTo(5_000L);

        assertThat(meterRegistry.find("hikaricp.connections.max")
                .tag("pool", OutboxWorkerDataSource.POOL_NAME).gauge()).isNotNull();

        assertThatThrownBy(() -> new OutboxWorkerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword(),
                "com.mysql.cj.jdbc.Driver", 0, Duration.ofSeconds(5), new EmptyMeterRegistryProvider()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboxWorkerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword(),
                "com.mysql.cj.jdbc.Driver", 17, Duration.ofSeconds(5), new EmptyMeterRegistryProvider()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboxWorkerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword(),
                "com.mysql.cj.jdbc.Driver", 4, Duration.ofMillis(100), new EmptyMeterRegistryProvider()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboxWorkerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword(),
                "com.mysql.cj.jdbc.Driver", 4, Duration.ofSeconds(30), new EmptyMeterRegistryProvider()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void saturatedWorkerPoolDoesNotBlockPaymentAndSaturatedPaymentPoolDoesNotBlockWorker() throws Exception {
        // 1. Exhaust 100% of outbox-worker-pool -> Payment must still succeed on primary pool
        List<Connection> heldWorkerConnections = new ArrayList<>();
        try {
            for (int i = 0; i < workerDataSource.pool().getMaximumPoolSize(); i++) {
                heldWorkerConnections.add(workerDataSource.pool().getConnection());
            }
            PaymentReceipt receipt = payments.topup(101, "bulkhead-pay-1", new TopupInput(31, 250, "bulkhead"));
            assertThat(receipt.referenceCode()).isNotNull();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE status='PENDING'", Long.class))
                    .isEqualTo(1L);
        } finally {
            for (Connection conn : heldWorkerConnections) conn.close();
        }

        // 2. Exhaust 100% of primary Payment pool -> OutboxWorker must still drain on outbox-worker-pool
        HikariDataSource primary = (HikariDataSource) primaryDataSource;
        List<Connection> heldPrimaryConnections = new ArrayList<>();
        try {
            for (int i = 0; i < primary.getMaximumPoolSize(); i++) {
                heldPrimaryConnections.add(primary.getConnection());
            }
            assertThat(worker.pollOnce()).isTrue();
        } finally {
            for (Connection conn : heldPrimaryConnections) conn.close();
        }

        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events", String.class)).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications", Long.class)).isEqualTo(1L);
    }

    private static final class EmptyMeterRegistryProvider
            implements org.springframework.beans.factory.ObjectProvider<MeterRegistry> {
        @Override public MeterRegistry getObject(Object... args) { throw new UnsupportedOperationException(); }
        @Override public MeterRegistry getIfAvailable() { return null; }
        @Override public MeterRegistry getIfUnique() { return null; }
        @Override public MeterRegistry getObject() { throw new UnsupportedOperationException(); }
    }
}
