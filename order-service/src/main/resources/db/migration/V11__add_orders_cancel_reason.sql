SET @ddl = IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'orders' AND COLUMN_NAME = 'cancel_reason') = 0,
  'ALTER TABLE `orders` ADD COLUMN `cancel_reason` varchar(32) COLLATE utf8mb4_unicode_ci DEFAULT NULL, ALGORITHM=INSTANT',
  'DO 0'
);
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
