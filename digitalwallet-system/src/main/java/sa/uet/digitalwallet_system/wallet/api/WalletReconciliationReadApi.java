package sa.uet.digitalwallet_system.wallet.api;

import java.util.List;

public interface WalletReconciliationReadApi {
    List<WalletBalanceRow> scanBalances(long afterWalletId, int limit);
}
