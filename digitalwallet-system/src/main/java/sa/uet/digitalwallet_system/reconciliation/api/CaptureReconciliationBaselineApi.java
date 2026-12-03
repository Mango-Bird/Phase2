package sa.uet.digitalwallet_system.reconciliation.api;

public interface CaptureReconciliationBaselineApi {
    BaselineReport capture(CaptureBaselineInput input);
}
