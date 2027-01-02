ALTER TABLE `settlements`
  ADD COLUMN `return_shipping_fee_amount` decimal(12,2) NOT NULL DEFAULT 0;

ALTER TABLE `settlement_summaries`
  ADD COLUMN `return_shipping_fee_amount` decimal(12,2) NOT NULL DEFAULT 0;

ALTER TABLE `settlement_refunds`
  ADD COLUMN `return_shipping_fee` decimal(12,2) NOT NULL DEFAULT 0;
