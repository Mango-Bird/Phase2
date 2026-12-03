package sa.uet.digitalwallet_system.reconciliation.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ReconciliationReport(UUID runId, UUID baselineId, long cutoffTransactionId,
        ReconciliationStatus status, long walletsScanned, long matchedCount,
        long findingCount, long insufficientCount, Instant startedAt, Instant completedAt,
        String errorCode, List<ReconciliationFinding> findings) {
    public ReconciliationReport {
        findings = List.copyOf(findings);
    }
}
