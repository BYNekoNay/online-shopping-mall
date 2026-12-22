-- =============================================================================
-- V11 增量迁移（Issue #30 / #8：订单完成时间 complete_time）
-- 背景：订单确认收货后缺少独立完成时间，售后 15 天时效与详情展示曾用 update_time 代理。
-- 适用：已按 V1 建库的存量环境。V1__init_schema.sql 已并入该列，
--       新环境/重置环境（scripts/reset-demo.sh）直接跑 V1 即可，本脚本可跳过。
-- 幂等：先查 information_schema.COLUMNS，列已存在则跳过，可重复执行。
-- 执行：mysql -uroot -p mall < V11__order_complete_time.sql
-- =============================================================================

SET @sql = (SELECT IF(COUNT(*) = 0,
  'ALTER TABLE `orders` ADD COLUMN `complete_time` DATETIME DEFAULT NULL COMMENT ''确认收货完成时间（售后时效起算）'' AFTER `pay_time`',
  'SELECT 1')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'orders' AND COLUMN_NAME = 'complete_time');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 历史已完成订单回填：优先 update_time，缺失时退回 create_time
UPDATE `orders`
SET `complete_time` = COALESCE(`update_time`, `create_time`)
WHERE `status` = 4 AND `complete_time` IS NULL;