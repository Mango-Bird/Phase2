package sa.uet.digitalwallet_system.reconciliation.application;

import java.math.BigInteger;
import java.time.*;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import sa.uet.digitalwallet_system.payment.api.*;
import sa.uet.digitalwallet_system.reconciliation.api.*;
import sa.uet.digitalwallet_system.reconciliation.application.port.out.*;
import sa.uet.digitalwallet_system.wallet.api.*;

@Service @Slf4j
class ReconciliationService implements RunReconciliationApi {
    private static final BigInteger MAX_BALANCE = BigInteger.valueOf(Long.MAX_VALUE);
    private final WalletReconciliationReadApi wallets;
    private final PaymentReconciliationReadApi payments;
    private final ReconciliationStore store;
    private final ReconciliationObservationPort observations;
    private final TransactionTemplate snapshot;

    ReconciliationService(WalletReconciliationReadApi wallets, PaymentReconciliationReadApi payments,
            ReconciliationStore store, ReconciliationObservationPort observations,
            PlatformTransactionManager transactions) {
        this.wallets = wallets; this.payments = payments; this.store = store; this.observations = observations;
        snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override public ReconciliationReport run(ReconciliationInput input) {
        UUID runId = UUID.randomUUID(); Instant started = Instant.now();
        log.info("reconciliation_started runId={} baselineId={}", runId, input.baselineId());
        ReconciliationReport report;
        try {
            report = snapshot.execute(status -> inspect(input, runId, started));
            store.saveReport(Objects.requireNonNull(report));
            report.findings().forEach(f -> observations.finding(f.type()));
        } catch (RuntimeException failure) {
            Instant completed = Instant.now();
            report = new ReconciliationReport(runId, input.baselineId(), 0, ReconciliationStatus.FAILED,
                    0, 0, 0, 0, started, completed, "EXECUTION_FAILURE", List.of());
            try { store.saveReport(report); }
            catch (RuntimeException persistenceFailure) {
                log.error("reconciliation_failure_report_not_persisted runId={} errorType={}", runId,
                        persistenceFailure.getClass().getSimpleName());
            }
            log.error("reconciliation_failed runId={} errorType={}", runId, failure.getClass().getSimpleName());
        }
        observations.runFinished(report.status(), Duration.between(started, report.completedAt()));
        log.info("reconciliation_finished runId={} status={} scanned={} findings={}", runId,
                report.status(), report.walletsScanned(), report.findingCount());
        return report;
    }

    private ReconciliationReport inspect(ReconciliationInput input, UUID runId, Instant started) {
        var baseline = store.requireCompleteBaseline(input.baselineId());
        long cutoff = payments.lastCommittedTransactionId();
        long afterWallet = 0, scanned = 0, matched = 0, insufficient = 0;
        boolean partial = false;
        var findings = new ArrayList<ReconciliationFinding>(Math.min(input.maxFindings(), 1_024));
        scan: while (true) {
            var page = wallets.scanBalances(afterWallet, input.batchSize());
            if (page.isEmpty()) break;
            var ids = page.stream().map(WalletBalanceRow::walletId).toList();
            var baselineMembers = store.findBaselineMembers(input.baselineId(), ids);
            var openings = store.findOpenings(input.baselineId(), ids);
            var deltas = new HashMap<Long, BigInteger>();
            payments.sumDeltas(ids, baseline.cutoffTransactionId()).forEach(row -> deltas.put(row.walletId(), row.delta()));
            for (var wallet : page) {
                scanned++;
                var opening = openings.get(wallet.walletId());
                BigInteger openingBalance;
                if (opening == null) {
                    if (!baselineMembers.contains(wallet.walletId())) openingBalance = BigInteger.ZERO;
                    else {
                        insufficient++;
                        if (!add(findings, input.maxFindings(), finding(runId, wallet, FindingType.INSUFFICIENT_DATA,
                                null, null, null, "OPENING_NOT_AVAILABLE"))) { partial = true; break scan; }
                        continue;
                    }
                } else if (opening.cutoffTransactionId() != baseline.cutoffTransactionId()) {
                    insufficient++;
                    if (!add(findings, input.maxFindings(), finding(runId, wallet, FindingType.INSUFFICIENT_DATA,
                            opening.balance(), null, null, "OPENING_CUTOFF_MISMATCH"))) { partial = true; break scan; }
                    continue;
                } else openingBalance = opening.balance();

                BigInteger expected = openingBalance.add(deltas.getOrDefault(wallet.walletId(), BigInteger.ZERO));
                if (wallet.balance().signum() < 0 || expected.signum() < 0 || expected.compareTo(MAX_BALANCE) > 0) {
                    if (!add(findings, input.maxFindings(), finding(runId, wallet, FindingType.MONEY_INVARIANT,
                            openingBalance, expected, wallet.balance().subtract(expected), "BALANCE_OUT_OF_RANGE"))) {
                        partial = true; break scan;
                    }
                } else if (!expected.equals(wallet.balance())) {
                    if (!add(findings, input.maxFindings(), finding(runId, wallet, FindingType.BALANCE_MISMATCH,
                            openingBalance, expected, wallet.balance().subtract(expected), "ACTUAL_DIFFERS_FROM_HISTORY"))) {
                        partial = true; break scan;
                    }
                } else matched++;
            }
            afterWallet = page.getLast().walletId();
            if (page.size() < input.batchSize()) break;
        }
        Instant completed = Instant.now();
        return new ReconciliationReport(runId, input.baselineId(), cutoff,
                partial ? ReconciliationStatus.PARTIAL : ReconciliationStatus.COMPLETED,
                scanned, matched, findings.size(), insufficient, started, completed, null, findings);
    }

    private static boolean add(List<ReconciliationFinding> target, int max, ReconciliationFinding finding) {
        if (target.size() >= max) return false;
        target.add(finding); return true;
    }

    private static ReconciliationFinding finding(UUID runId, WalletBalanceRow wallet, FindingType type,
            BigInteger opening, BigInteger expected, BigInteger delta, String detail) {
        return new ReconciliationFinding(runId, wallet.walletId(), type, opening, expected,
                wallet.balance(), delta, detail, Instant.now());
    }
}
