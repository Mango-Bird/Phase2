package sa.uet.digitalwallet_system.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import sa.uet.digitalwallet_system.payment.api.PaymentReconciliationReadApi;
import sa.uet.digitalwallet_system.payment.api.PaymentCommandApi;
import sa.uet.digitalwallet_system.payment.api.TopupInput;
import sa.uet.digitalwallet_system.identity.api.RegisterUserInput;
import sa.uet.digitalwallet_system.onboarding.api.RegisterAccountApi;
import sa.uet.digitalwallet_system.wallet.api.WalletReconciliationReadApi;
import sa.uet.digitalwallet_system.reconciliation.api.*;

@Testcontainers
@SpringBootTest(properties = "app.jwt.secret=c10-reconciliation-test-only-signing-secret-0123456789")
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class ReconciliationIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("c10_reconciliation").withUsername("test_user").withPassword("test_password");

    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired CaptureReconciliationBaselineApi baselines;
    @Autowired RunReconciliationApi reconciliations;
    @Autowired MeterRegistry meters;
    @Autowired TransactionTemplate transaction;
    @Autowired PaymentCommandApi payments;
    @Autowired RegisterAccountApi registration;
    @MockitoSpyBean PaymentReconciliationReadApi paymentReads;
    @MockitoSpyBean WalletReconciliationReadApi walletReads;

    @BeforeEach void seed() {
        jdbc.update("DELETE FROM reconciliation_findings"); jdbc.update("DELETE FROM reconciliation_runs");
        jdbc.update("DELETE FROM reconciliation_openings"); jdbc.update("DELETE FROM reconciliation_baseline_wallets");
        jdbc.update("DELETE FROM reconciliation_baselines");
        jdbc.update("DELETE FROM outbox_events"); jdbc.update("DELETE FROM idempotency_requests");
        jdbc.update("DELETE FROM transactions"); jdbc.update("DELETE FROM linked_bank_accounts");
        jdbc.update("DELETE FROM wallets"); jdbc.update("DELETE FROM users");
        jdbc.update("""
                INSERT INTO users(id,username,password_hash,full_name,email,role,created_at) VALUES
                (1,'one','hash','One','one@c10.test','ROLE_USER',UTC_TIMESTAMP(6)),
                (2,'two','hash','Two','two@c10.test','ROLE_USER',UTC_TIMESTAMP(6)),
                (3,'three','hash','Three','three@c10.test','ROLE_USER',UTC_TIMESTAMP(6))
                """);
        jdbc.update("""
                INSERT INTO wallets(id,user_id,wallet_number,balance,status,version,created_at,updated_at) VALUES
                (10,1,'C10-ONE',100,'ACTIVE',0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
                (20,2,'C10-TWO',50,'FROZEN',0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
                (30,3,'C10-THREE',700,'CLOSED',0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """);
        jdbc.update("""
                INSERT INTO linked_bank_accounts(id,wallet_id,bank_code,bank_name,account_number_masked,holder_name,status,linked_at)
                VALUES (100,10,'C10','C10 Bank','******0010','One','ACTIVE',UTC_TIMESTAMP(6))
                """);
    }

    @Test void healthyMixedMoneyEffectsNonZeroLegacyAndPaginationHaveNoFalsePositive() {
        UUID baseline = capture(2);
        tx(1001, "TOPUP", null, 10L, 100);       // 100 -> 200
        tx(1002, "WITHDRAW", 10L, null, 30);     // 200 -> 170
        tx(1003, "TRANSFER", 10L, 20L, 50);      // 170 -> 120; 50 -> 100
        jdbc.update("UPDATE wallets SET balance=120 WHERE id=10");
        jdbc.update("UPDATE wallets SET balance=100 WHERE id=20");

        var report = reconciliations.run(new ReconciliationInput(baseline, 2, 100));

        assertThat(report.status()).isEqualTo(ReconciliationStatus.COMPLETED);
        assertThat(report.walletsScanned()).isEqualTo(3);
        assertThat(report.matchedCount()).isEqualTo(3);
        assertThat(report.findings()).isEmpty();
        assertThat(count("transactions")).isEqualTo(3);
        assertThat(balance(10)).isEqualTo(120);
    }

    @Test void realPaymentFlowAndIdempotentReplayCountOneCommittedTransaction() {
        UUID baseline = capture(500);
        String key = UUID.randomUUID().toString();

        var first = payments.topup(1, key, new TopupInput(100, 25, "qa09 healthy"));
        var replay = payments.topup(1, key, new TopupInput(100, 25, "qa09 healthy"));
        var report = reconciliations.run(ReconciliationInput.defaults(baseline));

        assertThat(first.referenceCode()).isEqualTo(replay.referenceCode());
        assertThat(replay.replayed()).isTrue();
        assertThat(count("transactions")).isEqualTo(1);
        assertThat(count("outbox_events")).isEqualTo(1);
        assertThat(report.findings()).isEmpty();
        assertThat(balance(10)).isEqualTo(125);
    }

    @Test void detectsIncorrectBalanceAndMissingHistoryWithExactExpectedActualDelta() {
        UUID baseline = capture(500);
        tx(1101, "TOPUP", null, 10L, 20);
        jdbc.update("UPDATE wallets SET balance=127 WHERE id=10");

        var wrongBalance = reconciliations.run(ReconciliationInput.defaults(baseline));
        var first = wrongBalance.findings().getFirst();
        assertThat(first.type()).isEqualTo(FindingType.BALANCE_MISMATCH);
        assertThat(first.walletId()).isEqualTo(10);
        assertThat(first.openingBalance()).isEqualTo(100);
        assertThat(first.expectedBalance()).isEqualTo(120);
        assertThat(first.actualBalance()).isEqualTo(127);
        assertThat(first.delta()).isEqualTo(7);

        jdbc.update("UPDATE wallets SET balance=120 WHERE id=10");
        jdbc.update("DELETE FROM transactions WHERE id=1101");
        var missingHistory = reconciliations.run(ReconciliationInput.defaults(baseline));
        var second = missingHistory.findings().getFirst();
        assertThat(second.type()).isEqualTo(FindingType.BALANCE_MISMATCH);
        assertThat(second.expectedBalance()).isEqualTo(100);
        assertThat(second.actualBalance()).isEqualTo(120);
        assertThat(second.delta()).isEqualTo(20);
        assertThat(meters.find("digitalwallet.reconciliation.findings").tag("type", "balance_mismatch").counter().count())
                .isGreaterThanOrEqualTo(2);
    }

    @Test void distinguishesMissingLegacyOpeningFromPostBaselineWallet() {
        UUID baseline = capture(500);
        jdbc.update("DELETE FROM reconciliation_openings WHERE baseline_id=? AND wallet_id=30", baseline.toString());
        jdbc.update("INSERT INTO users(id,username,password_hash,full_name,email,role,created_at) SELECT 4,'four','hash','Four','four@c10.test','ROLE_USER',DATE_ADD(captured_at,INTERVAL 1 SECOND) FROM reconciliation_baselines WHERE baseline_id=?", baseline.toString());
        jdbc.update("INSERT INTO wallets(id,user_id,wallet_number,balance,status,version,created_at,updated_at) SELECT 40,4,'C10-FOUR',0,'ACTIVE',0,DATE_ADD(captured_at,INTERVAL 1 SECOND),DATE_ADD(captured_at,INTERVAL 1 SECOND) FROM reconciliation_baselines WHERE baseline_id=?", baseline.toString());

        var report = reconciliations.run(ReconciliationInput.defaults(baseline));

        assertThat(report.insufficientCount()).isEqualTo(1);
        assertThat(report.findings()).singleElement().satisfies(f -> {
            assertThat(f.walletId()).isEqualTo(30);
            assertThat(f.type()).isEqualTo(FindingType.INSUFFICIENT_DATA);
            assertThat(f.expectedBalance()).isNull();
        });
        assertThat(report.matchedCount()).isEqualTo(3);
    }

    @Test void repeatableReadPreventsFalsePositiveDuringConcurrentCommittedPayment() throws Exception {
        UUID baseline = capture(500);
        CountDownLatch reachedDeltaRead = new CountDownLatch(1);
        CountDownLatch paymentCommitted = new CountDownLatch(1);
        AtomicBoolean pauseOnce = new AtomicBoolean(true);
        PaymentReconciliationReadApi target = AopTestUtils.getUltimateTargetObject(paymentReads);
        doAnswer(invocation -> {
            if (pauseOnce.compareAndSet(true, false)) {
                reachedDeltaRead.countDown();
                assertThat(paymentCommitted.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(target).sumDeltas(anyList(), anyLong());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<ReconciliationReport> running = executor.submit(() -> reconciliations.run(ReconciliationInput.defaults(baseline)));
            assertThat(reachedDeltaRead.await(10, TimeUnit.SECONDS)).isTrue();
            transaction.executeWithoutResult(status -> {
                tx(1201, "TOPUP", null, 10L, 25);
                jdbc.update("UPDATE wallets SET balance=125,version=version+1 WHERE id=10");
            });
            paymentCommitted.countDown();
            var duringTraffic = running.get(15, TimeUnit.SECONDS);
            assertThat(duringTraffic.status()).isEqualTo(ReconciliationStatus.COMPLETED);
            assertThat(duringTraffic.findings()).isEmpty();
            assertThat(reconciliations.run(ReconciliationInput.defaults(baseline)).findings()).isEmpty();
        } finally {
            paymentCommitted.countDown(); executor.shutdownNow();
        }
    }

    @Test void onboardingCommittedAfterBaselineSnapshotIsAZeroOpeningMemberWithoutTimestampOrIdOrdering() throws Exception {
        CountDownLatch snapshotEstablished = new CountDownLatch(1);
        CountDownLatch onboardingCommitted = new CountDownLatch(1);
        AtomicBoolean pauseOnce = new AtomicBoolean(true);
        WalletReconciliationReadApi target = AopTestUtils.getUltimateTargetObject(walletReads);
        doAnswer(invocation -> {
            if (pauseOnce.compareAndSet(true, false)) {
                snapshotEstablished.countDown();
                assertThat(onboardingCommitted.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(target).scanBalances(anyLong(), org.mockito.ArgumentMatchers.anyInt());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        UUID baseline = UUID.randomUUID();
        try {
            Future<BaselineReport> capturing = executor.submit(() -> baselines.capture(
                    new CaptureBaselineInput(baseline, true, 500)));
            assertThat(snapshotEstablished.await(10, TimeUnit.SECONDS)).isTrue();
            var account = registration.register(new RegisterUserInput("boundary", "C10-boundary-password-123!",
                    "Boundary", "boundary@c10.test"));
            long wallet = account.wallet().id();
            long bank = 8_000 + wallet;
            jdbc.update("""
                    INSERT INTO linked_bank_accounts(id,wallet_id,bank_code,bank_name,account_number_masked,holder_name,status,linked_at)
                    VALUES (?,?,'C10','C10 Bank','******0010','Boundary','ACTIVE',UTC_TIMESTAMP(6))
                    """, bank, wallet);
            onboardingCommitted.countDown();
            assertThat(capturing.get(15, TimeUnit.SECONDS).walletCount()).isEqualTo(3);

            payments.topup(account.user().id(), UUID.randomUUID().toString(), new TopupInput(bank, 25, "boundary"));
            var report = reconciliations.run(ReconciliationInput.defaults(baseline));

            assertThat(report.status()).isEqualTo(ReconciliationStatus.COMPLETED);
            assertThat(report.findings()).isEmpty();
            assertThat(report.matchedCount()).isEqualTo(4);
            assertThat(balance(wallet)).isEqualTo(25);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reconciliation_baseline_wallets WHERE baseline_id=? AND wallet_id=?",
                    Long.class, baseline.toString(), wallet)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reconciliation_openings WHERE baseline_id=? AND wallet_id=?",
                    Long.class, baseline.toString(), wallet)).isZero();
        } finally {
            onboardingCommitted.countDown(); executor.shutdownNow();
        }
    }

    @Test void boundedFindingsProducePartialRunAndNeverChangeMoneyData() {
        UUID baseline = capture(1);
        jdbc.update("UPDATE wallets SET balance=balance+1");
        long txBefore = count("transactions");

        var report = reconciliations.run(new ReconciliationInput(baseline, 1, 1));

        assertThat(report.status()).isEqualTo(ReconciliationStatus.PARTIAL);
        assertThat(report.findings()).hasSize(1);
        assertThat(count("transactions")).isEqualTo(txBefore);
        assertThat(balance(10)).isEqualTo(101);
        assertThat(balance(20)).isEqualTo(51);
        assertThat(balance(30)).isEqualTo(701);
    }

    @Test void wideIntermediateArithmeticReportsMoneyInvariantInsteadOfOverflowing() {
        jdbc.update("UPDATE wallets SET balance=? WHERE id=10", Long.MAX_VALUE);
        UUID baseline = capture(500);
        tx(1301, "TOPUP", null, 10L, Long.MAX_VALUE);
        tx(1302, "TOPUP", null, 10L, Long.MAX_VALUE);

        var report = reconciliations.run(ReconciliationInput.defaults(baseline));

        assertThat(report.findings()).singleElement().satisfies(f -> {
            assertThat(f.type()).isEqualTo(FindingType.MONEY_INVARIANT);
            assertThat(f.expectedBalance()).isEqualTo(new java.math.BigInteger("27670116110564327421"));
        });
    }

    @Test void databaseOrInputFailureIsNotReportedAsMoneyDiscrepancy() {
        var report = reconciliations.run(ReconciliationInput.defaults(UUID.randomUUID()));
        assertThat(report.status()).isEqualTo(ReconciliationStatus.FAILED);
        assertThat(report.findings()).isEmpty();
        assertThat(report.errorCode()).isEqualTo("EXECUTION_FAILURE");
    }

    @Test void reconciliationDeltaPlansExposeTheWatermarkIndexes() {
        String sourcePlan = jdbc.queryForObject("EXPLAIN FORMAT=JSON SELECT source_wallet_id,amount FROM transactions WHERE id>0 AND source_wallet_id IN (10,20)", String.class);
        String targetPlan = jdbc.queryForObject("EXPLAIN FORMAT=JSON SELECT target_wallet_id,amount FROM transactions WHERE id>0 AND target_wallet_id IN (10,20)", String.class);
        assertThat(sourcePlan).contains("idx_tx_source_reconcile");
        assertThat(targetPlan).contains("idx_tx_target_reconcile");
    }

    @Test void baselineCaptureRequiresExplicitWriterDrainConfirmation() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> baselines.capture(
                new CaptureBaselineInput(UUID.randomUUID(), false, 100)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("stopped and drained");
    }

    private UUID capture(int batch) {
        UUID id = UUID.randomUUID();
        var result = baselines.capture(new CaptureBaselineInput(id, true, batch));
        assertThat(result.walletCount()).isEqualTo(3);
        return id;
    }

    private void tx(long id, String type, Long source, Long target, long amount) {
        Long bank = type.equals("TRANSFER") ? null : 100L;
        jdbc.update("INSERT INTO transactions(id,reference_code,type,source_wallet_id,target_wallet_id,linked_bank_account_id,amount,created_at) VALUES (?,?,?,?,?,?,?,UTC_TIMESTAMP(6))",
                id, UUID.randomUUID().toString(), type, source, target, bank, amount);
    }
    private long balance(long wallet) { return jdbc.queryForObject("SELECT balance FROM wallets WHERE id=?", Long.class, wallet); }
    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM "+table, Long.class); }
}
