-- C10-B: immutable opening snapshots and reconciliation reports.
-- V4 belongs to C07-B and must be present on main before this migration is merged.
-- These two indexes match the accepted (wallet_id, transaction-id watermark) read contract.
ALTER TABLE transactions
    ADD INDEX idx_tx_source_reconcile (source_wallet_id, id),
    ADD INDEX idx_tx_target_reconcile (target_wallet_id, id);

CREATE TABLE reconciliation_baselines (
    baseline_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cutoff_transaction_id BIGINT NOT NULL,
    wallet_count BIGINT NOT NULL DEFAULT 0,
    started_at DATETIME(6) NOT NULL,
    captured_at DATETIME(6) NULL,
    CONSTRAINT chk_recon_baseline_status CHECK (status IN ('CAPTURING','COMPLETE')),
    CONSTRAINT chk_recon_baseline_cutoff CHECK (cutoff_transaction_id >= 0),
    CONSTRAINT chk_recon_baseline_count CHECK (wallet_count >= 0),
    CONSTRAINT chk_recon_baseline_complete CHECK (
        (status='CAPTURING' AND captured_at IS NULL)
        OR (status='COMPLETE' AND captured_at IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE reconciliation_openings (
    baseline_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wallet_id BIGINT NOT NULL,
    opening_balance BIGINT NOT NULL,
    opening_last_transaction_id BIGINT NOT NULL,
    captured_at DATETIME(6) NOT NULL,
    PRIMARY KEY (baseline_id, wallet_id),
    CONSTRAINT fk_recon_opening_baseline FOREIGN KEY (baseline_id) REFERENCES reconciliation_baselines(baseline_id),
    CONSTRAINT chk_recon_opening_balance CHECK (opening_balance >= 0),
    CONSTRAINT chk_recon_opening_cutoff CHECK (opening_last_transaction_id >= 0),
    INDEX idx_recon_opening_wallet (wallet_id, baseline_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Membership is intentionally independent from openings. It distinguishes a
-- damaged/missing legacy opening from a wallet committed after the snapshot,
-- without relying on DATETIME conversion or AUTO_INCREMENT commit ordering.
CREATE TABLE reconciliation_baseline_wallets (
    baseline_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wallet_id BIGINT NOT NULL,
    PRIMARY KEY (baseline_id, wallet_id),
    CONSTRAINT fk_recon_member_baseline FOREIGN KEY (baseline_id) REFERENCES reconciliation_baselines(baseline_id),
    INDEX idx_recon_member_wallet (wallet_id, baseline_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE reconciliation_runs (
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    baseline_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cutoff_transaction_id BIGINT NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wallets_scanned BIGINT NOT NULL,
    matched_count BIGINT NOT NULL,
    finding_count BIGINT NOT NULL,
    insufficient_count BIGINT NOT NULL,
    error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    started_at DATETIME(6) NOT NULL,
    completed_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_recon_run_baseline FOREIGN KEY (baseline_id) REFERENCES reconciliation_baselines(baseline_id),
    CONSTRAINT chk_recon_run_status CHECK (status IN ('COMPLETED','PARTIAL','FAILED')),
    CONSTRAINT chk_recon_run_counts CHECK (
        cutoff_transaction_id >= 0 AND wallets_scanned >= 0 AND matched_count >= 0
        AND finding_count >= 0 AND insufficient_count >= 0
    ),
    CONSTRAINT chk_recon_run_error CHECK ((status='FAILED') = (error_code IS NOT NULL)),
    INDEX idx_recon_run_baseline_time (baseline_id, completed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE reconciliation_findings (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wallet_id BIGINT NOT NULL,
    finding_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    opening_balance DECIMAL(65,0) NULL,
    expected_balance DECIMAL(65,0) NULL,
    actual_balance DECIMAL(65,0) NOT NULL,
    delta DECIMAL(65,0) NULL,
    detail_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_recon_finding_run FOREIGN KEY (run_id) REFERENCES reconciliation_runs(run_id),
    CONSTRAINT chk_recon_finding_type CHECK (finding_type IN ('BALANCE_MISMATCH','INSUFFICIENT_DATA','MONEY_INVARIANT')),
    INDEX idx_recon_finding_run_wallet (run_id, wallet_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
