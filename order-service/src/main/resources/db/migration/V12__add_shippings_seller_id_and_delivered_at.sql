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
JOIN (
  SELECT `order_id`, MIN(`seller_id`) AS `seller_id`
  FROM `order_items`
  GROUP BY `order_id`
  HAVING MIN(`seller_id`) = MAX(`seller_id`)
) single_seller ON single_seller.`order_id` = s.`order_id`
SET s.`seller_id` = single_seller.`seller_id`
WHERE s.`seller_id` IS NULL;

UPDATE `shippings` s
JOIN `orders` o ON o.`id` = s.`order_id`
SET s.`delivered_at` = CASE WHEN o.`status` = 'DELIVERED' THEN o.`updated_at` ELSE s.`updated_at` END
WHERE s.`status` = 'DELIVERED'
  AND s.`delivered_at` IS NULL
  AND o.`status` IN ('DELIVERED', 'REFUNDED');
