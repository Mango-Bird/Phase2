WITH wallet_ledger AS (
    SELECT w.id AS wallet_id,
           w.wallet_number,
           w.balance AS actual_balance,
           COALESCE(SUM(CASE
               WHEN t.type = 'TOPUP' AND t.target_wallet_id = w.id THEN t.amount
               WHEN t.type = 'WITHDRAW' AND t.source_wallet_id = w.id THEN -t.amount
               WHEN t.type = 'TRANSFER' AND t.target_wallet_id = w.id THEN t.amount
               WHEN t.type = 'TRANSFER' AND t.source_wallet_id = w.id THEN -t.amount
               ELSE 0 END), 0) AS expected_balance
    FROM wallets w
    LEFT JOIN transactions t
      ON t.source_wallet_id = w.id OR t.target_wallet_id = w.id
    GROUP BY w.id, w.wallet_number, w.balance
)
SELECT 'wallets' AS check_name,
       COUNT(*) AS total_count,
       COALESCE(SUM(actual_balance <> expected_balance), 0) AS failure_count,
       COALESCE(SUM(actual_balance < 0), 0) AS negative_count
FROM wallet_ledger;

SELECT 'transaction_outbox' AS check_name,
       (SELECT COUNT(*) FROM transactions) AS transaction_count,
       (SELECT COUNT(*) FROM outbox_events WHERE event_type = 'payment.completed.v1') AS event_count,
       (SELECT COUNT(*)
          FROM transactions t
          LEFT JOIN outbox_events o
            ON o.aggregate_id = t.id
           AND o.event_type = 'payment.completed.v1'
         WHERE o.event_id IS NULL) AS missing_event_count,
       (SELECT COUNT(*)
          FROM outbox_events o
          LEFT JOIN transactions t
            ON t.id = o.aggregate_id
         WHERE o.event_type = 'payment.completed.v1' AND t.id IS NULL) AS orphan_event_count;

SELECT 'outbox_status' AS check_name,
       COALESCE(SUM(status = 'PENDING'), 0) AS pending_count,
       COALESCE(SUM(status = 'CLAIMED'), 0) AS claimed_count,
       COALESCE(SUM(status = 'DONE'), 0) AS done_count,
       COALESCE(SUM(status = 'DEAD'), 0) AS dead_count,
       COUNT(*) AS total_count
FROM outbox_events;

SELECT 'inbox' AS check_name,
       COUNT(*) AS inbox_count,
       (SELECT COUNT(*) FROM (
           SELECT event_id, recipient_id, channel
           FROM notifications
           GROUP BY event_id, recipient_id, channel
           HAVING COUNT(*) > 1
       ) duplicate_deliveries) AS duplicate_count
FROM notifications;
