package sa.uet.digitalwallet_system.reconciliation.api;

import java.util.UUID;

public record CaptureBaselineInput(UUID baselineId, boolean writersDrainedConfirmed, int batchSize) {
    public CaptureBaselineInput {
        if (baselineId == null || batchSize < 1 || batchSize > 1_000) {
            throw new IllegalArgumentException("baselineId is required and batchSize must be 1..1000");
        }
    }
}
