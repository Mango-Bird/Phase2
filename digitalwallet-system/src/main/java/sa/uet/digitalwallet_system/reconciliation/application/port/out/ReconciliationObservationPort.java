package sa.uet.digitalwallet_system.reconciliation.application.port.out;

import java.time.Duration;
import sa.uet.digitalwallet_system.reconciliation.api.FindingType;
import sa.uet.digitalwallet_system.reconciliation.api.ReconciliationStatus;

public interface ReconciliationObservationPort {
    void runFinished(ReconciliationStatus status, Duration duration);
    void finding(FindingType type);
}
