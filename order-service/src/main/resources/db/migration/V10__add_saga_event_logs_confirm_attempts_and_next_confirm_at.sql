SET @ddl = IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'saga_event_logs'
      AND COLUMN_NAME IN ('confirm_attempts', 'next_confirm_at')) = 0,
  'ALTER TABLE `saga_event_logs` ADD COLUMN `confirm_attempts` int NOT NULL DEFAULT 0, ADD COLUMN `next_confirm_at` datetime(6) DEFAULT NULL, ALGORITHM=INSTANT',
  'DO 0'
);
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
