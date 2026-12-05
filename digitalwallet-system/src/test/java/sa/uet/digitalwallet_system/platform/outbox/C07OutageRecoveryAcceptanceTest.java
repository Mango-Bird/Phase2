package sa.uet.digitalwallet_system.platform.outbox;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import sa.uet.digitalwallet_system.payment.api.PaymentCommandApi;
import sa.uet.digitalwallet_system.payment.api.TopupInput;
import sa.uet.digitalwallet_system.payment.api.TransferInput;
import sa.uet.digitalwallet_system.payment.api.WithdrawInput;
import sa.uet.digitalwallet_system.platform.api.observability.CorrelationIdProvider;
import sa.uet.digitalwallet_system.platform.api.outbox.EventHandlerPort;
import sa.uet.digitalwallet_system.platform.observability.OutboxWorkerMonitor;
import sa.uet.digitalwallet_system.wallet.api.WalletQueryApi;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(properties = {
        "app.jwt.secret=c07-outage-acceptance-secret-0123456789",
        "app.outbox.worker.enabled=false",
        "logging.level.sa.uet.digitalwallet_system.platform.outbox.OutboxWorker=WARN",
        "management.server.port=0"
})
class C07OutageRecoveryAcceptanceTest {
    private static final int ACCOUNTS = 200;
    private static final int REQUESTS_PER_SECOND = 100;
    private static final int OUTAGE_SECONDS = 300;

    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("c07_outage").withUsername("test_user").withPassword("test_password");

    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PaymentCommandApi payments;
    @Autowired WalletQueryApi wallets;
    @Autowired OutboxWorker configuredWorker;
    @Autowired JdbcOutboxWorkerStore workerStore;
    @Autowired List<EventHandlerPort> handlers;
    @Autowired CorrelationIdProvider correlationIds;
    @Autowired OutboxWorkerMonitor monitor;
    @Autowired DataSource dataSource;
    @Value("${app.outbox.worker.concurrency}") int workerConcurrency;
    @Value("${app.outbox.worker.batch-size}") int batchSize;
    @Value("${app.outbox.worker.poll-interval}") Duration pollInterval;
    @Value("${app.outbox.worker.idle-poll-interval}") Duration idlePollInterval;
    @Value("${app.outbox.worker.lease}") Duration lease;
    @Value("${app.outbox.worker.max-attempts}") int maxAttempts;
    @Value("${app.outbox.worker.retry-jitter-max}") Duration retryJitterMax;

    @Test
    @Timeout(value = 9, unit = TimeUnit.MINUTES)
    void paymentContinuesDuringFiveMinuteWorkerOutageAndBoundedBacklogDrains() throws Exception {
        seedAccounts();
        assertThat(configuredWorker.isRunning()).isFalse();
        assertThat(monitor.health().getStatus())
                .isEqualTo(org.springframework.boot.health.contributor.Status.OUT_OF_SERVICE);

        AtomicInteger paymentSuccess = new AtomicInteger();
        AtomicInteger readSuccess = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        Map<String, AtomicInteger> failureTypes = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<Long> paymentLatencyNanos = new ConcurrentLinkedQueue<>();
        ExecutorService load = Executors.newFixedThreadPool(32);
        long campaignStarted = System.nanoTime();
        for (int operation = 0; operation < REQUESTS_PER_SECOND * OUTAGE_SECONDS; operation++) {
            long target = campaignStarted + TimeUnit.MILLISECONDS.toNanos(operation * 10L);
            long remaining = target - System.nanoTime();
            if (remaining > 0) LockSupport.parkNanos(remaining);
            int sequence = operation;
            load.submit(() -> executeOperation(sequence, paymentSuccess, readSuccess, failures, failureTypes,
                    paymentLatencyNanos));
        }
        load.shutdown();
        assertThat(load.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        awaitDeadline(campaignStarted + TimeUnit.SECONDS.toNanos(OUTAGE_SECONDS));
        Duration outage = Duration.ofNanos(System.nanoTime() - campaignStarted);

        long backlog = count("SELECT COUNT(*) FROM outbox_events WHERE status='PENDING'");
        assertThat(outage).isGreaterThanOrEqualTo(Duration.ofMinutes(5));
        assertThat(readSuccess.get()).isEqualTo(15_000);
        assertThat(paymentSuccess.get()).isGreaterThanOrEqualTo(13_500);
        assertThat(backlog).isEqualTo(paymentSuccess.get());
        assertThat(count("SELECT COUNT(*) FROM notifications")).isZero();
        long paymentP95Millis = percentileMillis(paymentLatencyNanos, 0.95);
        long paymentMaxMillis = percentileMillis(paymentLatencyNanos, 1.0);
        System.out.printf("C07_QA05_OUTAGE outage_ms=%d requests=%d reads_ok=%d payments_ok=%d failures=%d "
                        + "failure_types=%s backlog=%d payment_p95_ms=%d payment_max_ms=%d%n", outage.toMillis(),
                REQUESTS_PER_SECOND * OUTAGE_SECONDS, readSuccess.get(), paymentSuccess.get(),
                failures.get(), failureTypes, backlog, paymentP95Millis, paymentMaxMillis);

        OutboxWorker recoveryWorker = createRecoveryWorker();
        HikariDataSource hikari = (HikariDataSource) dataSource;
        AtomicInteger peakActiveConnections = new AtomicInteger();
        long drainStarted = System.nanoTime();
        long drainCompletedAt;
        recoveryWorker.start();
        try {
            long drainDeadline = drainStarted + Duration.ofMinutes(2).toNanos();
            long remaining;
            while ((remaining = count("SELECT COUNT(*) FROM outbox_events WHERE status IN ('PENDING','CLAIMED')")) > 0
                    && System.nanoTime() < drainDeadline) {
                peakActiveConnections.accumulateAndGet(
                        hikari.getHikariPoolMXBean().getActiveConnections(), Math::max);
                TimeUnit.MILLISECONDS.sleep(100);
            }
            drainCompletedAt = System.nanoTime();
        } finally {
            recoveryWorker.stop();
        }
        assertThat(recoveryWorker.isRunning()).isFalse();
        Duration drainDuration = Duration.ofNanos(drainCompletedAt - drainStarted);

        long events = count("SELECT COUNT(*) FROM outbox_events");
        long done = count("SELECT COUNT(*) FROM outbox_events WHERE status='DONE'");
        long pending = count("SELECT COUNT(*) FROM outbox_events WHERE status='PENDING'");
        long claimed = count("SELECT COUNT(*) FROM outbox_events WHERE status='CLAIMED'");
        long dead = count("SELECT COUNT(*) FROM outbox_events WHERE status='DEAD'");
        long notifications = count("SELECT COUNT(*) FROM notifications");
        long duplicates = count("""
                SELECT COUNT(*) FROM (
                    SELECT event_id,recipient_id,channel,COUNT(*) copies FROM notifications
                    GROUP BY event_id,recipient_id,channel HAVING copies>1
                ) duplicate_notifications
                """);

        double throughput = done / Math.max(0.001, drainDuration.toNanos() / 1_000_000_000.0);
        System.out.printf("C07_QA05_SCHEDULER implementation=scheduleWithFixedDelay worker_instances=1 scheduler_concurrency=%d "
                        + "initial_delay_ms=0 poll_delay_ms=%d batch_size=%d lease_ms=%d max_attempts=%d "
                        + "idle_poll_interval_ms=%d retry_jitter_max_ms=%d hikari_max_pool=%d hikari_min_idle=%d hikari_peak_active=%d "
                        + "mysql_version=%s java_version=%s os=%s os_arch=%s processors=%d max_heap_bytes=%d%n",
                workerConcurrency, pollInterval.toMillis(), batchSize, lease.toMillis(), maxAttempts,
                idlePollInterval.toMillis(), retryJitterMax.toMillis(), hikari.getMaximumPoolSize(), hikari.getMinimumIdle(),
                peakActiveConnections.get(), jdbc.queryForObject("SELECT VERSION()", String.class),
                System.getProperty("java.version"), System.getProperty("os.name"), System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
        System.out.printf("C07_QA05 outage_ms=%d recovery_workers=%d requests=%d reads_ok=%d payments_ok=%d failures=%d "
                        + "failure_types=%s payment_p95_ms=%d payment_max_ms=%d backlog=%d drain_ms=%d "
                        + "throughput_eps=%.2f events=%d done=%d pending=%d claimed=%d dead=%d notifications=%d duplicates=%d%n",
                outage.toMillis(), workerConcurrency, REQUESTS_PER_SECOND * OUTAGE_SECONDS, readSuccess.get(), paymentSuccess.get(),
                failures.get(), failureTypes, paymentP95Millis, paymentMaxMillis, backlog, drainDuration.toMillis(),
                throughput, events, done, pending, claimed, dead, notifications, duplicates);

        assertThat(drainDuration).isLessThan(Duration.ofMinutes(2));
        assertThat(events).isEqualTo(paymentSuccess.get());
        assertThat(done).isEqualTo(events);
        assertThat(pending).isZero();
        assertThat(claimed).isZero();
        assertThat(dead).isZero();
        assertThat(notifications).isGreaterThanOrEqualTo(events);
        assertThat(duplicates).isZero();
    }

    private void executeOperation(int sequence, AtomicInteger paymentSuccess, AtomicInteger readSuccess,
                                  AtomicInteger failures, Map<String, AtomicInteger> failureTypes,
                                  ConcurrentLinkedQueue<Long> paymentLatencyNanos) {
        int actorIndex = sequence % ACCOUNTS;
        long actor = 10_000L + actorIndex;
        int slot = sequence % REQUESTS_PER_SECOND;
        long paymentStarted = slot < 50 ? 0 : System.nanoTime();
        try {
            if (slot < 50) {
                wallets.getOwnedWallet(actor);
                readSuccess.incrementAndGet();
            } else if (slot < 66) {
                payments.topup(actor, key(sequence), new TopupInput(30_000L + actorIndex, 1_000, "C07-QA05"));
                paymentSuccess.incrementAndGet();
            } else if (slot < 91) {
                int targetIndex = (actorIndex + slot + 1) % ACCOUNTS;
                payments.transfer(actor, key(sequence), new TransferInput(walletNumber(targetIndex), 1_000, "C07-QA05"));
                paymentSuccess.incrementAndGet();
            } else {
                payments.withdraw(actor, key(sequence), new WithdrawInput(30_000L + actorIndex, 1_000, "C07-QA05"));
                paymentSuccess.incrementAndGet();
            }
        } catch (RuntimeException failure) {
            failures.incrementAndGet();
            failureTypes.computeIfAbsent(failure.getClass().getSimpleName(), ignored -> new AtomicInteger()).incrementAndGet();
        } finally {
            if (paymentStarted != 0) paymentLatencyNanos.add(System.nanoTime() - paymentStarted);
        }
    }

    private OutboxWorker createRecoveryWorker() {
        return new OutboxWorker(workerStore, handlers, monitor, correlationIds, true,
                workerConcurrency, batchSize, lease, pollInterval, idlePollInterval, maxAttempts, retryJitterMax,
                "qa05-worker");
    }

    private static long percentileMillis(ConcurrentLinkedQueue<Long> observations, double percentile) {
        List<Long> sorted = observations.stream().sorted(Comparator.naturalOrder()).toList();
        if (sorted.isEmpty()) return 0;
        int index = Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * percentile) - 1);
        return TimeUnit.NANOSECONDS.toMillis(sorted.get(index));
    }

    private void seedAccounts() {
        for (int index = 0; index < ACCOUNTS; index++) {
            long actor = 10_000L + index;
            long wallet = 20_000L + index;
            jdbc.update("""
                    INSERT INTO users(id,username,password_hash,full_name,email,role,created_at)
                    VALUES (?,?,?,?,?,'ROLE_USER',UTC_TIMESTAMP())
                    """, actor, "c07-user-" + index, "hash", "C07 User " + index,
                    "c07-user-" + index + "@example.com");
            jdbc.update("""
                    INSERT INTO wallets(id,user_id,wallet_number,balance,status,version,created_at,updated_at)
                    VALUES (?,?,?,100000000,'ACTIVE',0,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                    """, wallet, actor, walletNumber(index));
            jdbc.update("""
                    INSERT INTO linked_bank_accounts(id,wallet_id,bank_code,bank_name,account_number_masked,
                        holder_name,status,linked_at)
                    VALUES (?,?,'C07','C07 Test Bank','******1234',?,'ACTIVE',UTC_TIMESTAMP())
                    """, 30_000L + index, wallet, "C07 User " + index);
        }
    }

    private long count(String sql) { return jdbc.queryForObject(sql, Long.class); }
    private static String key(int sequence) { return "c07-qa05-" + sequence; }
    private static String walletNumber(int index) { return "C07W" + String.format("%016d", index); }

    private static void awaitDeadline(long deadlineNanos) throws InterruptedException {
        long remaining;
        while ((remaining = deadlineNanos - System.nanoTime()) > 0) {
            TimeUnit.NANOSECONDS.sleep(remaining);
        }
    }
}
