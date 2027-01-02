SET @ddl = IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'shippings'
      AND COLUMN_NAME IN ('seller_id', 'delivered_at')) = 0,
  'ALTER TABLE `shippings` ADD COLUMN `seller_id` bigint DEFAULT NULL, ADD COLUMN `delivered_at` datetime(6) DEFAULT NULL, ALGORITHM=INSTANT',
  'DO 0'
);
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

COMMIT;
SET TRANSACTION ISOLATION LEVEL READ COMMITTED;

UPDATE `shippings` s
SET s.`seller_id` = (
  SELECT IF(MIN(oi.`seller_id`) = MAX(oi.`seller_id`), MIN(oi.`seller_id`), NULL)
  FROM `order_items` oi
  WHERE oi.`order_id` = s.`order_id`
)
WHERE s.`seller_id` IS NULL;

UPDATE `shippings` s
SET s.`delivered_at` = (
  SELECT CASE o.`status` WHEN 'DELIVERED' THEN o.`updated_at` WHEN 'REFUNDED' THEN s.`updated_at` END
  FROM `orders` o
  WHERE o.`id` = s.`order_id`
)
WHERE s.`status` = 'DELIVERED'
  AND s.`delivered_at` IS NULL;
