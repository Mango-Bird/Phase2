package sa.uet.digitalwallet_system.payment.application;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import sa.uet.digitalwallet_system.payment.api.PaymentReconciliationReadApi;
import sa.uet.digitalwallet_system.payment.api.WalletDeltaRow;

@Service
class PaymentReconciliationReadService implements PaymentReconciliationReadApi {
    private final JdbcTemplate jdbc;

    PaymentReconciliationReadService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public long lastCommittedTransactionId() {
        Long value = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM transactions", Long.class);
        return value == null ? 0 : value;
    }

    @Override
    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public List<WalletDeltaRow> sumDeltas(List<Long> walletIds, long afterTransactionId) {
        if (walletIds == null || walletIds.isEmpty()) return List.of();
        if (walletIds.size() > 1_000 || afterTransactionId < 0 || walletIds.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new IllegalArgumentException("walletIds must contain 1..1000 positive ids and watermark must be non-negative");
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(walletIds.size(), "?"));
        String sql = """
                SELECT wallet_id, SUM(delta) AS delta
                  FROM (
                    SELECT target_wallet_id AS wallet_id, CAST(amount AS DECIMAL(65,0)) AS delta
                      FROM transactions
                     WHERE id > ? AND target_wallet_id IN (%s)
                    UNION ALL
                    SELECT source_wallet_id AS wallet_id, -CAST(amount AS DECIMAL(65,0)) AS delta
                      FROM transactions
                     WHERE id > ? AND source_wallet_id IN (%s)
                  ) effects
                 GROUP BY wallet_id
                """.formatted(placeholders, placeholders);
        var args = new java.util.ArrayList<Object>(2 + walletIds.size() * 2);
        args.add(afterTransactionId); args.addAll(walletIds);
        args.add(afterTransactionId); args.addAll(walletIds);
        return jdbc.query(sql, (rs, row) -> new WalletDeltaRow(
                rs.getLong("wallet_id"), rs.getBigDecimal("delta").toBigIntegerExact()), args.toArray());
    }
}
