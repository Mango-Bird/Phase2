package sa.uet.digitalwallet_system.reconciliation.application;

import java.time.Instant;
import java.util.LinkedHashMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import sa.uet.digitalwallet_system.payment.api.PaymentReconciliationReadApi;
import sa.uet.digitalwallet_system.reconciliation.api.*;
import sa.uet.digitalwallet_system.reconciliation.application.port.out.ReconciliationStore;
import sa.uet.digitalwallet_system.wallet.api.WalletReconciliationReadApi;

@Service
class ReconciliationBaselineService implements CaptureReconciliationBaselineApi {
    private final WalletReconciliationReadApi wallets;
    private final PaymentReconciliationReadApi payments;
    private final ReconciliationStore store;
    private final TransactionTemplate snapshot;

    ReconciliationBaselineService(WalletReconciliationReadApi wallets, PaymentReconciliationReadApi payments,
            ReconciliationStore store, PlatformTransactionManager transactions) {
        this.wallets = wallets; this.payments = payments; this.store = store;
        snapshot = new TransactionTemplate(transactions);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    @Override public BaselineReport capture(CaptureBaselineInput input) {
        if (!input.writersDrainedConfirmed()) {
            throw new IllegalStateException("Writers must be stopped and drained before capturing an opening baseline");
        }
        return snapshot.execute(status -> {
            Instant started = Instant.now();
            long cutoff = payments.lastCommittedTransactionId();
            store.beginBaseline(input.baselineId(), cutoff, started);
            long after = 0, count = 0;
            while (true) {
                var page = wallets.scanBalances(after, input.batchSize());
                if (page.isEmpty()) break;
                var values = new LinkedHashMap<Long, java.math.BigInteger>();
                for (var wallet : page) values.put(wallet.walletId(), wallet.balance());
                store.appendOpenings(input.baselineId(), cutoff, started, values);
                count += page.size(); after = page.getLast().walletId();
                if (page.size() < input.batchSize()) break;
            }
            Instant captured = Instant.now();
            store.completeBaseline(input.baselineId(), count, captured);
            return new BaselineReport(input.baselineId(), cutoff, count, captured);
        });
    }
}
