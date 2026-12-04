package sa.uet.digitalwallet_system.reconciliation.adapter.out;

import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import sa.uet.digitalwallet_system.reconciliation.api.ReconciliationReport;
import sa.uet.digitalwallet_system.reconciliation.application.port.out.ReconciliationStore;

@Repository
public class JdbcReconciliationStore implements ReconciliationStore {
    private final JdbcTemplate jdbc;

    public JdbcReconciliationStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override public void beginBaseline(UUID id, long cutoff, Instant startedAt) {
        jdbc.update("INSERT INTO reconciliation_baselines(baseline_id,status,cutoff_transaction_id,wallet_count,started_at) VALUES (?,'CAPTURING',?,0,?)",
                id.toString(), cutoff, Timestamp.from(startedAt));
    }

    @Override public void appendOpenings(UUID id, long cutoff, Instant at, Map<Long, BigInteger> balances) {
        jdbc.batchUpdate("INSERT INTO reconciliation_baseline_wallets(baseline_id,wallet_id) VALUES (?,?)",
                balances.keySet(), balances.size(), (ps, walletId) -> {
                    ps.setString(1, id.toString()); ps.setLong(2, walletId);
                });
        jdbc.batchUpdate("INSERT INTO reconciliation_openings(baseline_id,wallet_id,opening_balance,opening_last_transaction_id,captured_at) VALUES (?,?,?,?,?)",
                balances.entrySet(), balances.size(), (ps, entry) -> {
                    ps.setString(1, id.toString()); ps.setLong(2, entry.getKey());
                    ps.setLong(3, entry.getValue().longValueExact()); ps.setLong(4, cutoff);
                    ps.setTimestamp(5, Timestamp.from(at));
                });
    }

    @Override public Set<Long> findBaselineMembers(UUID id, List<Long> walletIds) {
        if (walletIds.isEmpty()) return Set.of();
        String marks = String.join(",", Collections.nCopies(walletIds.size(), "?"));
        var args = new ArrayList<Object>(); args.add(id.toString()); args.addAll(walletIds);
        return new HashSet<>(jdbc.query("SELECT wallet_id FROM reconciliation_baseline_wallets WHERE baseline_id=? AND wallet_id IN ("+marks+")",
                (rs, row) -> rs.getLong(1), args.toArray()));
    }

    @Override public void completeBaseline(UUID id, long count, Instant at) {
        if (jdbc.update("UPDATE reconciliation_baselines SET status='COMPLETE',wallet_count=?,captured_at=? WHERE baseline_id=? AND status='CAPTURING'",
                count, Timestamp.from(at), id.toString()) != 1) throw new IllegalStateException("Baseline is not capturable");
    }

    @Override public BaselineRow requireCompleteBaseline(UUID id) {
        var rows = jdbc.query("SELECT cutoff_transaction_id,wallet_count,captured_at FROM reconciliation_baselines WHERE baseline_id=? AND status='COMPLETE'",
                (rs, n) -> new BaselineRow(id, rs.getLong(1), rs.getLong(2), rs.getTimestamp(3).toInstant()), id.toString());
        if (rows.size() != 1) throw new IllegalArgumentException("Complete reconciliation baseline not found");
        return rows.getFirst();
    }

    @Override public Map<Long, OpeningRow> findOpenings(UUID id, List<Long> walletIds) {
        if (walletIds.isEmpty()) return Map.of();
        String marks = String.join(",", Collections.nCopies(walletIds.size(), "?"));
        var args = new ArrayList<Object>(); args.add(id.toString()); args.addAll(walletIds);
        var result = new HashMap<Long, OpeningRow>();
        jdbc.query("SELECT wallet_id,opening_balance,opening_last_transaction_id FROM reconciliation_openings WHERE baseline_id=? AND wallet_id IN ("+marks+")",
                rs -> { long wallet = rs.getLong(1); result.put(wallet, new OpeningRow(wallet, rs.getBigDecimal(2).toBigIntegerExact(), rs.getLong(3))); }, args.toArray());
        return result;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void saveReport(ReconciliationReport report) {
        jdbc.update("""
                INSERT INTO reconciliation_runs(run_id,baseline_id,cutoff_transaction_id,status,wallets_scanned,matched_count,finding_count,insufficient_count,error_code,started_at,completed_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, report.runId().toString(), report.baselineId().toString(), report.cutoffTransactionId(), report.status().name(),
                report.walletsScanned(), report.matchedCount(), report.findingCount(), report.insufficientCount(), report.errorCode(),
                Timestamp.from(report.startedAt()), Timestamp.from(report.completedAt()));
        jdbc.batchUpdate("""
                INSERT INTO reconciliation_findings(run_id,wallet_id,finding_type,opening_balance,expected_balance,actual_balance,delta,detail_code,created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, report.findings(), report.findings().size(), (ps, f) -> {
                    ps.setString(1, report.runId().toString()); ps.setLong(2, f.walletId()); ps.setString(3, f.type().name());
                    setNumber(ps, 4, f.openingBalance()); setNumber(ps, 5, f.expectedBalance());
                    setNumber(ps, 6, f.actualBalance()); setNumber(ps, 7, f.delta());
                    ps.setString(8, f.detailCode()); ps.setTimestamp(9, Timestamp.from(f.reconciledAt()));
                });
    }

    private static void setNumber(java.sql.PreparedStatement ps, int index, BigInteger value) throws java.sql.SQLException {
        if (value == null) ps.setNull(index, java.sql.Types.DECIMAL);
        else ps.setBigDecimal(index, new java.math.BigDecimal(value));
    }
}
