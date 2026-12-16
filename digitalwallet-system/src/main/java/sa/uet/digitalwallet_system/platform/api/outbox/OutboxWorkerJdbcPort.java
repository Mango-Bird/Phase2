package sa.uet.digitalwallet_system.platform.api.outbox;

/**
 * JDBC write port bound to the isolated outbox worker bulkhead pool so event handlers
 * participate in the exact same database transaction as outbox completion.
 */
public interface OutboxWorkerJdbcPort {
    int update(String sql, Object... args);
}
