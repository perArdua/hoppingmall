SET @ddl = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `payments` ADD INDEX `idx_payments_status_created_at` (`status`, `created_at`), ALGORITHM=INPLACE, LOCK=NONE',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'payments' AND INDEX_NAME = 'idx_payments_status_created_at'
);
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
