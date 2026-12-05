-- C07-B compatibility roll-forward.
-- Main released V6 before the reserved V4 was merged. V4 remains immutable for
-- databases that already applied it. V7 creates the same objects only when both
-- are absent; a partial schema is rejected instead of being repaired silently.

DROP PROCEDURE IF EXISTS c07_notification_inbox_roll_forward_v7;

DELIMITER //
CREATE PROCEDURE c07_notification_inbox_roll_forward_v7()
BEGIN
    DECLARE notification_table_count INT DEFAULT 0;

    SELECT COUNT(*)
      INTO notification_table_count
      FROM information_schema.TABLES
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME IN ('notifications', 'outbox_replay_audit');

    IF notification_table_count = 0 THEN
        CREATE TABLE notifications (
            id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
            recipient_id BIGINT NOT NULL,
            channel VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'IN_APP',
            kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
            transaction_reference CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
            created_at DATETIME(6) NOT NULL,
            CONSTRAINT uq_notifications_delivery UNIQUE (event_id, recipient_id, channel),
            CONSTRAINT fk_notifications_event FOREIGN KEY (event_id) REFERENCES outbox_events(event_id),
            CONSTRAINT fk_notifications_recipient FOREIGN KEY (recipient_id) REFERENCES users(id),
            CONSTRAINT chk_notifications_channel CHECK (channel = 'IN_APP'),
            CONSTRAINT chk_notifications_kind CHECK (kind IN ('TOPUP','WITHDRAW','TRANSFER_SENT','TRANSFER_RECEIVED')),
            INDEX idx_notifications_inbox (recipient_id, created_at, id)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

        CREATE TABLE outbox_replay_audit (
            id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
            actor_id BIGINT NOT NULL,
            previous_attempts INT NOT NULL,
            replayed_at DATETIME(6) NOT NULL,
            CONSTRAINT fk_outbox_replay_event FOREIGN KEY (event_id) REFERENCES outbox_events(event_id),
            CONSTRAINT fk_outbox_replay_actor FOREIGN KEY (actor_id) REFERENCES users(id),
            CONSTRAINT chk_outbox_replay_attempts CHECK (previous_attempts >= 0 AND previous_attempts <= 5),
            INDEX idx_outbox_replay_event_time (event_id, replayed_at, id)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
    ELSEIF notification_table_count <> 2 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'C07-B V7 refuses a partial notification schema';
    END IF;
END//
DELIMITER ;

CALL c07_notification_inbox_roll_forward_v7();
DROP PROCEDURE c07_notification_inbox_roll_forward_v7;
