package sa.uet.digitalwallet_system.wallet.api;

import java.math.BigInteger;
import java.time.Instant;

public record WalletBalanceRow(long walletId, BigInteger balance, Instant createdAt) {
}
