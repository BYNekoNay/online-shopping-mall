-- =============================================================================
-- V12 增量迁移（Issue #13 H1：积分流水实际变动字段 actual_deduct）
-- 背景：积分记账 change_amount 与实际作用于余额的变动可能不同（如清零过期清理）。
-- 适用：已按 V1 建库的存量环境。V1__init_schema.sql 已并入该列，
--       新环境/重置环境（scripts/reset-demo.sh）直接跑 V1 即可，本脚本可跳过。
-- 幂等：先查 information_schema.COLUMNS，列已存在则跳过，可重复执行。
-- 执行：mysql -uroot -p mall < V12__points_record_actual_deduct.sql
-- =============================================================================

SET @sql = (SELECT IF(COUNT(*) = 0,
  'ALTER TABLE `points_record` ADD COLUMN `actual_deduct` INT DEFAULT NULL COMMENT ''实际作用于用户余额的积分变动（清零过期清理时可与 change_amount 不同）'' AFTER `change_amount`',
  'SELECT 1')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'points_record' AND COLUMN_NAME = 'actual_deduct');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 历史流水回填：按原记账金额近似回填
UPDATE `points_record`
SET `actual_deduct` = `change_amount`
WHERE `actual_deduct` IS NULL;