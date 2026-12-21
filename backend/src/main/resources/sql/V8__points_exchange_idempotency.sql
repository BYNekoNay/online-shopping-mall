-- =============================================================================
-- V8 增量迁移（积分兑换幂等 + 数量追溯，2026-12-21，审计 F-13/L-07）
-- 背景：积分兑换无幂等保护，双击/超时重试会重复扣积分、重复发货（F-13）；
--       兑换记录只存总积分不存数量，商品积分价变更后数量不可追溯（L-07）。
-- 适用：已按 V1 建库的存量环境。V1__init_schema.sql 已并入本脚本的表结构变更，
--       新环境/重置环境（scripts/reset-demo.sh）直接跑 V1 即可，本脚本可跳过。
-- 幂等：先查 information_schema，列/索引已存在则跳过，可重复执行。
-- 执行：mysql -uroot -p mall < V8__points_exchange_idempotency.sql
-- 注：V7 已被库存一致性批次占用（V7__stock_consistency_and_favorites.sql），本脚本顺延为 V8。
-- =============================================================================

SET @db_name = DATABASE();

-- -----------------------------------------------------------------------------
-- 1) quantity 列（L-07）：历史记录数量未知，按前端历史固定 quantity=1 回填默认值 1
-- -----------------------------------------------------------------------------
SET @has_quantity = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'points_exchange_log' AND COLUMN_NAME = 'quantity'
);
SET @sql_quantity = IF(@has_quantity = 0,
  'ALTER TABLE `points_exchange_log` ADD COLUMN `quantity` INT NOT NULL DEFAULT 1 COMMENT ''兑换数量''',
  'SELECT 1');
PREPARE stmt_quantity FROM @sql_quantity;
EXECUTE stmt_quantity;
DEALLOCATE PREPARE stmt_quantity;

-- -----------------------------------------------------------------------------
-- 2) request_id 列（F-13）：客户端幂等请求 ID，可空（兼容未传 requestId 的旧客户端）
-- -----------------------------------------------------------------------------
SET @has_request_id = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'points_exchange_log' AND COLUMN_NAME = 'request_id'
);
SET @sql_request_id = IF(@has_request_id = 0,
  'ALTER TABLE `points_exchange_log` ADD COLUMN `request_id` VARCHAR(64) DEFAULT NULL COMMENT ''客户端幂等请求ID''',
  'SELECT 1');
PREPARE stmt_request_id FROM @sql_request_id;
EXECUTE stmt_request_id;
DEALLOCATE PREPARE stmt_request_id;

-- -----------------------------------------------------------------------------
-- 3) 唯一键 uk_user_request(user_id, request_id)（F-13）：同一用户同一 requestId 只允许一条兑换记录。
--    MySQL 唯一键允许多个 NULL，未传 requestId 的记录不受影响。
--    注意：若存量数据已有重复 (user_id, request_id) 非空组合，需先清理再执行（历史数据 request_id 全为 NULL，无此问题）。
-- -----------------------------------------------------------------------------
SET @has_uk_user_request = (
  SELECT COUNT(*) FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'points_exchange_log'
    AND INDEX_NAME = 'uk_user_request' AND NON_UNIQUE = 0
);
SET @sql_uk = IF(@has_uk_user_request = 0,
  'ALTER TABLE `points_exchange_log` ADD UNIQUE KEY `uk_user_request` (`user_id`, `request_id`)',
  'SELECT 1');
PREPARE stmt_uk FROM @sql_uk;
EXECUTE stmt_uk;
DEALLOCATE PREPARE stmt_uk;
