package sa.uet.digitalwallet_system.wallet.api;

import java.math.BigInteger;

public record WalletBalanceRow(long walletId, BigInteger balance) {
}
