SELECT JSON_OBJECT(
  'users', (SELECT COUNT(*) FROM users),
  'wallets', (SELECT COUNT(*) FROM wallets),
  'walletBalanceSum', (SELECT COALESCE(SUM(balance), 0) FROM wallets),
  'linkedBanks', (SELECT COUNT(*) FROM linked_bank_accounts),
  'transactions', (SELECT COUNT(*) FROM transactions),
  'transactionAmountSum', (SELECT COALESCE(SUM(amount), 0) FROM transactions),
  'idempotency', (SELECT COUNT(*) FROM idempotency_requests),
  'outbox', (SELECT COUNT(*) FROM outbox_events),
  'outboxDone', (SELECT COUNT(*) FROM outbox_events WHERE status='DONE'),
  'outboxDead', (SELECT COUNT(*) FROM outbox_events WHERE status='DEAD'),
  'notifications', (SELECT COUNT(*) FROM notifications),
  'duplicateNotifications', (SELECT COUNT(*) FROM (
      SELECT event_id, recipient_id, channel FROM notifications
      GROUP BY event_id, recipient_id, channel HAVING COUNT(*) > 1
  ) duplicates),
  'reconciliationBaselines', (SELECT COUNT(*) FROM reconciliation_baselines),
  'reconciliationRuns', (SELECT COUNT(*) FROM reconciliation_runs),
  'reconciliationFindings', (SELECT COUNT(*) FROM reconciliation_findings),
  'flywayVersions', (SELECT GROUP_CONCAT(version ORDER BY installed_rank SEPARATOR ',')
      FROM flyway_schema_history WHERE success=1)
);
