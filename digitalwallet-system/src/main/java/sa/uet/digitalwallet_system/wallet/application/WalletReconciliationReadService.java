package sa.uet.digitalwallet_system.wallet.application;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import sa.uet.digitalwallet_system.wallet.api.WalletBalanceRow;
import sa.uet.digitalwallet_system.wallet.api.WalletReconciliationReadApi;

@Service
class WalletReconciliationReadService implements WalletReconciliationReadApi {
    private final JdbcTemplate jdbc;

    WalletReconciliationReadService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public List<WalletBalanceRow> scanBalances(long afterWalletId, int limit) {
        if (afterWalletId < 0 || limit < 1 || limit > 1_000) {
            throw new IllegalArgumentException("afterWalletId must be non-negative and limit must be 1..1000");
        }
        return jdbc.query("""
                SELECT id, balance, created_at
                  FROM wallets
                 WHERE id > ?
                 ORDER BY id
                 LIMIT ?
                """, (rs, row) -> new WalletBalanceRow(
                rs.getLong("id"), rs.getBigDecimal("balance").toBigIntegerExact(),
                rs.getTimestamp("created_at").toInstant()), afterWalletId, limit);
    }
}
