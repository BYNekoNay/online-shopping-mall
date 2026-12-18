-- =============================================================================
-- V5 增量迁移（P1 审计修复：recommend_result.sort_order，2026-12-18）
-- 背景：P1-1 要求类目打散（diversifyByCategory）后的顺序在落库与读 Redis 时不被
--       原始 score DESC 破坏，因此为 recommend_result 增加展示位次列 sort_order。
-- 适用：已按 V1 建库的存量环境。V1__init_schema.sql 已并入该列与索引，
--       新环境/重置环境（scripts/reset-demo.sh）直接跑 V1 即可，本脚本可跳过。
-- 幂等：先查 information_schema.COLUMNS / STATISTICS，已存在则跳过，可重复执行。
-- 执行：mysql -uroot -p mall < V5__recommend_sort_order.sql
-- =============================================================================

DROP PROCEDURE IF EXISTS `mall_add_column_if_absent`;
DROP PROCEDURE IF EXISTS `mall_add_index_if_absent`;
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

-- P1-1：类目打散后的展示位次（1 起）。存量数据保持 0，读取时回退按 score DESC。
CALL `mall_add_column_if_absent`('recommend_result', 'sort_order',
  '`sort_order` INT NOT NULL DEFAULT 0 COMMENT ''类目打散后的展示位次（1起），读取按 sort_order ASC, score DESC''');

CALL `mall_add_index_if_absent`('recommend_result', 'idx_user_id_sort',
  '`idx_user_id_sort` (`user_id`,`sort_order`)');

DROP PROCEDURE IF EXISTS `mall_add_column_if_absent`;
DROP PROCEDURE IF EXISTS `mall_add_index_if_absent`;
