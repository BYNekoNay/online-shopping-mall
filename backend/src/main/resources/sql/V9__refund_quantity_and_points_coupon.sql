-- Issue #16：行级退款数量；Issue #24：积分商品类型与绑定优惠券
-- 幂等补列（兼容 V1 已含新列的新库与已升级到 V8 的旧库）

SET @sql = (SELECT IF(COUNT(*) = 0,
  'ALTER TABLE `refund` ADD COLUMN `quantity` INT DEFAULT NULL COMMENT ''行级退款数量（为空/整单表示整单；#16）'' AFTER `amount`',
  'SELECT 1')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'refund' AND COLUMN_NAME = 'quantity');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (SELECT IF(COUNT(*) = 0,
  'ALTER TABLE `order_item` ADD COLUMN `spec_snapshot` VARCHAR(255) DEFAULT NULL COMMENT ''下单时 SKU 规格快照（#23）'' AFTER `sku_id`',
  'SELECT 1')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'order_item' AND COLUMN_NAME = 'spec_snapshot');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (SELECT IF(COUNT(*) = 0,
  'ALTER TABLE `points_goods` ADD COLUMN `goods_type` TINYINT NOT NULL DEFAULT 1 COMMENT ''1-实物，2-优惠券（#24）'' AFTER `stock`',
  'SELECT 1')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'points_goods' AND COLUMN_NAME = 'goods_type');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (SELECT IF(COUNT(*) = 0,
  'ALTER TABLE `points_goods` ADD COLUMN `coupon_id` BIGINT UNSIGNED DEFAULT NULL COMMENT ''优惠券类商品绑定的 coupon.id（#24）'' AFTER `goods_type`',
  'SELECT 1')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'points_goods' AND COLUMN_NAME = 'coupon_id');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;