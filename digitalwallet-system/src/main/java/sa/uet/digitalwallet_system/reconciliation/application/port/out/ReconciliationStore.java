package sa.uet.digitalwallet_system.reconciliation.application.port.out;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import sa.uet.digitalwallet_system.reconciliation.api.ReconciliationReport;

public interface ReconciliationStore {
    void beginBaseline(UUID baselineId, long cutoff, Instant startedAt);
    void appendOpenings(UUID baselineId, long cutoff, Instant capturedAt, Map<Long, BigInteger> balances);
    void completeBaseline(UUID baselineId, long walletCount, Instant capturedAt);
    BaselineRow requireCompleteBaseline(UUID baselineId);
    java.util.Set<Long> findBaselineMembers(UUID baselineId, List<Long> walletIds);
    Map<Long, OpeningRow> findOpenings(UUID baselineId, List<Long> walletIds);
    void saveReport(ReconciliationReport report);

    record BaselineRow(UUID id, long cutoffTransactionId, long walletCount, Instant capturedAt) {}
    record OpeningRow(long walletId, BigInteger balance, long cutoffTransactionId) {}
}
