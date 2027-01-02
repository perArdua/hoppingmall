SET @ddl = (
  SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `refund_event_logs` ADD INDEX `idx_refund_event_logs_refund_id` (`refund_id`), ALGORITHM=INPLACE, LOCK=NONE',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'refund_event_logs' AND INDEX_NAME = 'idx_refund_event_logs_refund_id'
);
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
