package sa.uet.digitalwallet_system.payment.api;

import java.util.List;

public interface PaymentReconciliationReadApi {
    long lastCommittedTransactionId();
    List<WalletDeltaRow> sumDeltas(List<Long> walletIds, long afterTransactionId);
}
