-- 第10批 P0：已有库补充 user.phone / user.email 唯一索引（幂等迁移）
-- 说明：MySQL UNIQUE 索引允许多个 NULL，不影响未填写手机号/邮箱的历史账号。

SET @db_name = DATABASE();

SET @has_uk_phone = (
  SELECT COUNT(*) FROM information_schema.statistics
  WHERE table_schema = @db_name AND table_name = 'user'
    AND index_name = 'uk_phone' AND non_unique = 0
);
SET @sql_phone = IF(@has_uk_phone = 0,
  'ALTER TABLE `user` ADD UNIQUE KEY `uk_phone` (`phone`)',
  'SELECT 1');
PREPARE stmt_phone FROM @sql_phone;
EXECUTE stmt_phone;
DEALLOCATE PREPARE stmt_phone;

SET @has_uk_email = (
  SELECT COUNT(*) FROM information_schema.statistics
  WHERE table_schema = @db_name AND table_name = 'user'
    AND index_name = 'uk_email' AND non_unique = 0
);
SET @sql_email = IF(@has_uk_email = 0,
  'ALTER TABLE `user` ADD UNIQUE KEY `uk_email` (`email`)',
  'SELECT 1');
PREPARE stmt_email FROM @sql_email;
EXECUTE stmt_email;
DEALLOCATE PREPARE stmt_email;