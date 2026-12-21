-- =============================================================================
-- V7 增量迁移（库存一致性 + 收藏去重，2026-12-21，审计 F-01/F-03/F-04/F-18）
-- 适用：已按 V1 建库的存量环境。V1__init_schema.sql 已并入本脚本的表结构变更，
--       新环境/重置环境（scripts/reset-demo.sh）直接跑 V1 即可，本脚本可跳过。
-- 幂等：先查 information_schema，列/索引已存在则跳过，可重复执行。
-- 执行：mysql -uroot -p mall < V7__stock_consistency_and_favorites.sql
--
-- 内容：
--   1) cart：合并历史重复行（sku_id=NULL 的重复行）+ sku_id_key 生成列唯一键，
--      使无 SKU 商品的并发加购也能命中唯一键回退合并（F-03）。
--   2) user_behavior：favorite_key 生成列唯一键，仅收藏（type=2）参与唯一约束，
--      浏览/购买/评价的多行记录不受影响（F-18）。
--   3) stock_compensation：Redis 库存归还失败的补偿记录表（F-04）。
-- =============================================================================

SET @db_name = DATABASE();

-- -----------------------------------------------------------------------------
-- 1) cart 重复行合并 + 生成列唯一键（F-03）
--    MySQL 唯一键对 NULL 不生效，sku_id=NULL 的行永不撞键。生成列 sku_id_key
--    把 NULL 归一为 0 后参与唯一键，应用层仍按 sku_id IS NULL 语义读写，无需改动
--    sku_id 本身的可空性（无 SKU 商品与多 SKU 商品共用本表）。
-- -----------------------------------------------------------------------------

-- 1a) 合并历史重复行：保留最小 id 的行，数量取合计并封顶 99（购物车单项上限）
UPDATE `cart` c
JOIN (
  SELECT `user_id`, `product_id`, IFNULL(`sku_id`, 0) AS k,
         MIN(`id`) AS keep_id, LEAST(SUM(`quantity`), 99) AS total_qty
  FROM `cart`
  GROUP BY `user_id`, `product_id`, IFNULL(`sku_id`, 0)
  HAVING COUNT(*) > 1
) m ON c.`id` = m.keep_id
SET c.`quantity` = m.total_qty;

DELETE c FROM `cart` c
JOIN (
  SELECT `user_id`, `product_id`, IFNULL(`sku_id`, 0) AS k, MIN(`id`) AS keep_id
  FROM `cart`
  GROUP BY `user_id`, `product_id`, IFNULL(`sku_id`, 0)
  HAVING COUNT(*) > 1
) m ON c.`user_id` = m.`user_id`
   AND c.`product_id` = m.`product_id`
   AND IFNULL(c.`sku_id`, 0) = m.k
   AND c.`id` <> m.keep_id;

-- 1b) 生成列 sku_id_key（不存在才加）
SET @has_sku_id_key = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'cart' AND COLUMN_NAME = 'sku_id_key'
);
SET @sql_cart_col = IF(@has_sku_id_key = 0,
  'ALTER TABLE `cart` ADD COLUMN `sku_id_key` BIGINT UNSIGNED GENERATED ALWAYS AS (IFNULL(`sku_id`, 0)) STORED COMMENT ''唯一键归一列：sku_id 为空时取 0''',
  'SELECT 1');
PREPARE stmt_cart_col FROM @sql_cart_col;
EXECUTE stmt_cart_col;
DEALLOCATE PREPARE stmt_cart_col;

-- 1c) 新唯一键 uk_user_product_sku_key（不存在才加）
SET @has_cart_uk_new = (
  SELECT COUNT(*) FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'cart'
    AND INDEX_NAME = 'uk_user_product_sku_key' AND NON_UNIQUE = 0
);
SET @sql_cart_uk = IF(@has_cart_uk_new = 0,
  'ALTER TABLE `cart` ADD UNIQUE KEY `uk_user_product_sku_key` (`user_id`, `product_id`, `sku_id_key`)',
  'SELECT 1');
PREPARE stmt_cart_uk FROM @sql_cart_uk;
EXECUTE stmt_cart_uk;
DEALLOCATE PREPARE stmt_cart_uk;

-- 1d) 删除旧唯一键 uk_user_product_sku（含可空列，对 NULL 行无效，已被新键取代）
SET @has_cart_uk_old = (
  SELECT COUNT(*) FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'cart'
    AND INDEX_NAME = 'uk_user_product_sku'
);
SET @sql_cart_drop = IF(@has_cart_uk_old > 0,
  'ALTER TABLE `cart` DROP INDEX `uk_user_product_sku`',
  'SELECT 1');
PREPARE stmt_cart_drop FROM @sql_cart_drop;
EXECUTE stmt_cart_drop;
DEALLOCATE PREPARE stmt_cart_drop;

-- -----------------------------------------------------------------------------
-- 2) user_behavior 收藏唯一键（F-18）
--    收藏（type=2）同用户同商品只应有一行；浏览/购买/评价天然多行，不能加整表
--    唯一键。生成列 favorite_key 仅在 type=2 时取 "user_id-product_id"，其余为
--    NULL（唯一键允许多个 NULL），从而只约束收藏行。
-- -----------------------------------------------------------------------------

-- 2a) 清理历史重复收藏（保留最小 id）
DELETE b FROM `user_behavior` b
JOIN (
  SELECT `user_id`, `product_id`, MIN(`id`) AS keep_id
  FROM `user_behavior`
  WHERE `behavior_type` = 2
  GROUP BY `user_id`, `product_id`
  HAVING COUNT(*) > 1
) m ON b.`user_id` = m.`user_id`
   AND b.`product_id` = m.`product_id`
   AND b.`behavior_type` = 2
   AND b.`id` <> m.keep_id;

-- 2b) 生成列 favorite_key（不存在才加）
SET @has_favorite_key = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'user_behavior' AND COLUMN_NAME = 'favorite_key'
);
SET @sql_fav_col = IF(@has_favorite_key = 0,
  'ALTER TABLE `user_behavior` ADD COLUMN `favorite_key` VARCHAR(64) GENERATED ALWAYS AS (IF(`behavior_type` = 2, CONCAT(`user_id`, ''-'', `product_id`), NULL)) STORED COMMENT ''收藏唯一键归一列：仅 type=2 非空''',
  'SELECT 1');
PREPARE stmt_fav_col FROM @sql_fav_col;
EXECUTE stmt_fav_col;
DEALLOCATE PREPARE stmt_fav_col;

-- 2c) 唯一键 uk_user_favorite（不存在才加）
SET @has_fav_uk = (
  SELECT COUNT(*) FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'user_behavior'
    AND INDEX_NAME = 'uk_user_favorite' AND NON_UNIQUE = 0
);
SET @sql_fav_uk = IF(@has_fav_uk = 0,
  'ALTER TABLE `user_behavior` ADD UNIQUE KEY `uk_user_favorite` (`favorite_key`)',
  'SELECT 1');
PREPARE stmt_fav_uk FROM @sql_fav_uk;
EXECUTE stmt_fav_uk;
DEALLOCATE PREPARE stmt_fav_uk;

-- -----------------------------------------------------------------------------
-- 3) stock_compensation：Redis 库存归还补偿表（F-04）
--    取消/退款事务提交后归还 Redis 预扣库存失败时落一条补偿记录，
--    StockReconcileTask 定时重试归还，超限置 status=2 并告警。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `stock_compensation` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `dimension` TINYINT NOT NULL COMMENT '库存维度：1-SKU，2-商品（无 SKU）',
  `target_id` BIGINT UNSIGNED NOT NULL COMMENT 'SKU ID 或商品 ID（按 dimension 区分）',
  `quantity` INT NOT NULL COMMENT '待归还数量',
  `retry_count` INT NOT NULL DEFAULT 0 COMMENT '已重试次数',
  `status` TINYINT NOT NULL DEFAULT 0 COMMENT '0-待重试，1-已完成，2-已放弃（重试超限）',
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_status_id` (`status`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Redis 库存归还补偿记录表';
