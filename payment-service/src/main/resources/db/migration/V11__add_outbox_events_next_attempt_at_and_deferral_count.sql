SET @ddl = IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'outbox_events'
      AND COLUMN_NAME IN ('next_attempt_at', 'deferral_count')) = 0,
  'ALTER TABLE `outbox_events` ADD COLUMN `next_attempt_at` datetime(6) DEFAULT NULL, ADD COLUMN `deferral_count` int NOT NULL DEFAULT 0, ALGORITHM=INSTANT',
  'DO 0'
);
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
