package sa.uet.digitalwallet_system.platform.outbox;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import sa.uet.digitalwallet_system.platform.api.outbox.OutboxWorkerJdbcPort;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * Bulkhead connection pool dedicated to OutboxWorker and its in-transaction event handlers.
 * Intentionally does not publish a Spring DataSource bean so the primary Payment/JPA DataSource
 * remains untouched and fully isolated from background outbox polling/delivery load.
 */
@Component
public class OutboxWorkerDataSource implements OutboxWorkerJdbcPort {
    public static final String POOL_NAME = "outbox-worker-pool";

    private final HikariDataSource pool;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate requiresNew;

    public OutboxWorkerDataSource(
            @Value("${spring.datasource.url}") String jdbcUrl,
            @Value("${spring.datasource.username}") String username,
            @Value("${spring.datasource.password}") String password,
            @Value("${spring.datasource.driver-class-name:com.mysql.cj.jdbc.Driver}") String driverClassName,
            @Value("${app.outbox.worker.max-pool-size:4}") int maxPoolSize,
            @Value("${app.outbox.worker.connection-timeout:5s}") Duration connectionTimeout,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        if (maxPoolSize < 1 || maxPoolSize > 16) {
            throw new IllegalArgumentException("outbox worker max pool size must be 1..16");
        }
        long connectionTimeoutMillis = connectionTimeout == null ? -1 : connectionTimeout.toMillis();
        if (connectionTimeoutMillis < 500 || connectionTimeoutMillis > 15_000) {
            throw new IllegalArgumentException("outbox worker connection timeout must be 500ms..15s");
        }

        HikariConfig config = new HikariConfig();
        config.setPoolName(POOL_NAME);
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setDriverClassName(driverClassName);
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(connectionTimeoutMillis);
        config.setConnectionInitSql("SET SESSION time_zone = '+00:00', innodb_lock_wait_timeout = 2");
        config.setInitializationFailTimeout(-1);
        MeterRegistry registry = meterRegistryProvider.getIfAvailable();
        if (registry != null) {
            config.setMetricRegistry(registry);
        }

        this.pool = new HikariDataSource(config);
        this.jdbc = new JdbcTemplate(this.pool);
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(this.pool);
        TransactionTemplate template = new TransactionTemplate(txManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNew = template;
    }

    JdbcTemplate jdbc() {
        return jdbc;
    }

    <T> T inNewTransaction(Supplier<T> action) {
        return requiresNew.execute(status -> action.get());
    }

    HikariDataSource pool() {
        return pool;
    }

    @Override
    public int update(String sql, Object... args) {
        return jdbc.update(sql, args);
    }

    @PreDestroy
    void close() {
        pool.close();
    }
}
