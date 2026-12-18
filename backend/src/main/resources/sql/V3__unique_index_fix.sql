-- =============================================================================
-- V3 增量迁移（P0 审计修复：唯一索引，2026-12-18）
-- 适用：已按 V1 建库的存量环境。V1__init_schema.sql 已并入这两个唯一索引，
--       新环境/重置环境（scripts/reset-demo.sh）直接跑 V1 即可，本脚本可跳过。
-- 幂等：先查 information_schema.STATISTICS，索引已存在则跳过，可重复执行。
-- 执行：mysql -uroot -p mall < V3__unique_index_fix.sql
--
-- 注意：若存量数据已存在重复组合，需先清理再执行（当前种子数据无重复）：
--   SELECT user_id, coupon_id, COUNT(*) FROM user_coupon GROUP BY 1,2 HAVING COUNT(*)>1;
--   SELECT related_order_id, type, COUNT(*) FROM points_record
--    WHERE related_order_id IS NOT NULL GROUP BY 1,2 HAVING COUNT(*)>1;
-- =============================================================================

DROP PROCEDURE IF EXISTS `mall_add_unique_index_if_absent`;
DELIMITER $$
CREATE PROCEDURE `mall_add_unique_index_if_absent`(
  IN p_table VARCHAR(64),
  IN p_index VARCHAR(64),
  IN p_columns VARCHAR(255)
)
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = p_table
      AND INDEX_NAME = p_index
  ) THEN
    SET @ddl = CONCAT('ALTER TABLE `', p_table, '` ADD UNIQUE KEY `', p_index, '` (', p_columns, ')');
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$
DELIMITER ;

-- P0-10：每人限领 1 张优惠券（receive() 的"先查后插"存在 TOCTOU，并发可超领）
CALL `mall_add_unique_index_if_absent`('user_coupon', 'uk_user_coupon', '`user_id`,`coupon_id`');

-- P0-11：积分流水订单维度幂等（防 clawback 重复扣回 / refundDeduct 双倍返还）
-- related_order_id 为 NULL 的记录（积分商城兑换 type=5）不受影响（唯一索引允许多个 NULL）
CALL `mall_add_unique_index_if_absent`('points_record', 'uk_order_type', '`related_order_id`,`type`');

DROP PROCEDURE IF EXISTS `mall_add_unique_index_if_absent`;
