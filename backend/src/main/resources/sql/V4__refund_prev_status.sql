-- =============================================================================
-- V4 增量迁移（P1 审计修复：refund.prev_order_status，2026-12-18）
-- 背景：P1-9 要求申请退款时把 orders.status 置为 6（退款中），审核拒绝后还原原状态。
--       orders 表没有 ship_time / complete_time 等时间戳可直接推导原状态，
--       因此在 refund 表快照记录申请前的订单状态。
-- 适用：已按 V1 建库的存量环境。V1__init_schema.sql 已并入该列，
--       新环境/重置环境（scripts/reset-demo.sh）直接跑 V1 即可，本脚本可跳过。
-- 幂等：先查 information_schema.COLUMNS，列已存在则跳过，可重复执行。
-- 执行：mysql -uroot -p mall < V4__refund_prev_status.sql
-- =============================================================================

DROP PROCEDURE IF EXISTS `mall_add_column_if_absent`;
DELIMITER $$
CREATE PROCEDURE `mall_add_column_if_absent`(
  IN p_table VARCHAR(64),
  IN p_column VARCHAR(64),
  IN p_ddl VARCHAR(500)
)
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = p_table
      AND COLUMN_NAME = p_column
  ) THEN
    SET @ddl = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN ', p_ddl);
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$
DELIMITER ;

-- P1-9：申请退款前的订单状态快照（审核拒绝时据此还原，避免订单永久卡在"退款中"）
CALL `mall_add_column_if_absent`('refund', 'prev_order_status',
  '`prev_order_status` TINYINT DEFAULT NULL COMMENT ''申请退款前的订单状态（审核拒绝时还原）''');

DROP PROCEDURE IF EXISTS `mall_add_column_if_absent`;
