package sa.uet.digitalwallet_system.reconciliation.api;

public interface RunReconciliationApi {
    ReconciliationReport run(ReconciliationInput input);
}
