package sa.uet.digitalwallet_system.reconciliation.api;

import java.math.BigInteger;
import java.time.Instant;
import java.util.UUID;

public record ReconciliationFinding(UUID runId, long walletId, FindingType type,
        BigInteger openingBalance, BigInteger expectedBalance, BigInteger actualBalance,
        BigInteger delta, String detailCode, Instant reconciledAt) {
}
