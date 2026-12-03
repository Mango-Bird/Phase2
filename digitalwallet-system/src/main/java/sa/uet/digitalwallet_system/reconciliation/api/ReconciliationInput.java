package sa.uet.digitalwallet_system.reconciliation.api;

import java.util.UUID;

public record ReconciliationInput(UUID baselineId, int batchSize, int maxFindings) {
    public ReconciliationInput {
        if (baselineId == null || batchSize < 1 || batchSize > 1_000 || maxFindings < 1 || maxFindings > 100_000) {
            throw new IllegalArgumentException("baselineId is required, batchSize must be 1..1000, maxFindings 1..100000");
        }
    }

    public static ReconciliationInput defaults(UUID baselineId) {
        return new ReconciliationInput(baselineId, 500, 10_000);
    }
}
