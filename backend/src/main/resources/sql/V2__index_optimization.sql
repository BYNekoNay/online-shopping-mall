-- =============================================================================
-- V2 增量迁移（E-4 大表索引优化，2026-08-16）
-- 适用：已按 V1 建库、需在线补充索引的环境。
-- 新环境直接跑 V1（索引已并入），本脚本可跳过。
-- 幂等（第7批 P2-22）：先查 information_schema.STATISTICS，索引已存在则跳过，可重复执行。
-- 执行：mysql -uroot -p mall < V2__index_optimization.sql
-- =============================================================================

DROP PROCEDURE IF EXISTS `mall_add_index_if_absent`;
DELIMITER $$
CREATE PROCEDURE `mall_add_index_if_absent`(
  IN p_table VARCHAR(64),
  IN p_index VARCHAR(64),
  IN p_ddl VARCHAR(500)
)
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = p_table
      AND INDEX_NAME = p_index
  ) THEN
    SET @ddl = CONCAT('ALTER TABLE `', p_table, '` ADD INDEX ', p_ddl);
    PREPARE stmt FROM @ddl;
    EXECUTE stmt;
    DEALLOCATE PREPARE stmt;
  END IF;
END$$
DELIMITER ;

-- E-4：user_behavior 行为推荐/浏览历史查询路径（WHERE user_id=? AND behavior_type=? ORDER BY create_time DESC）
-- 覆盖 A-1 浏览历史推荐 / D-5 购买推荐 / 首页行为统计
CALL `mall_add_index_if_absent`('user_behavior', 'idx_user_type_time',
  '`idx_user_type_time` (`user_id`, `behavior_type`, `create_time`)');

DROP PROCEDURE IF EXISTS `mall_add_index_if_absent`;

-- 说明：page_view_log（idx_user_id/idx_enter_time/idx_session_id）、
--       operation_log（idx_operator_id/idx_create_time）、
--       points_record（idx_user_id/idx_expire_time）现有索引已覆盖常用查询路径，无需补充。