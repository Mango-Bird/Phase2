package sa.uet.digitalwallet_system.payment.api;

import java.math.BigInteger;

public record WalletDeltaRow(long walletId, BigInteger delta) {
}
