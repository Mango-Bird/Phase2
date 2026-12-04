package sa.uet.digitalwallet_system.reconciliation.api;

import java.time.Instant;
import java.util.UUID;

public record BaselineReport(UUID baselineId, long cutoffTransactionId, long walletCount, Instant capturedAt) {
}
