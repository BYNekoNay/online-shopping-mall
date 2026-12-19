-- ============================================================
-- 初始化数据脚本
-- 在 V1__init_schema.sql 之后执行
-- 注意：管理员账号 admin 已由 V1__init_schema.sql 创建，此处不再重复插入
-- ============================================================

USE mall;

-- 测试消费者账号（H-11 修复：密码由 user123 轮换为 Mall@2026）
INSERT IGNORE INTO `user` (`username`, `password`, `nickname`, `role`, `status`, `points`)
VALUES (
    'testuser',
    '$2a$10$WvEVuxzCG5dhPoM7ZXN9cuKBo52OX7nySsVN/3/TiP0AKBD5NAt6u',
    '测试用户',
    1,
    1,
    100
);

-- 系统配置初始数据
INSERT IGNORE INTO `system_config` (`config_key`, `config_value`, `description`)
VALUES
    ('site_name', '智慧商城', '网站名称'),
    ('order_timeout_minutes', '30', '订单超时取消时间（分钟）'),
    ('recommend_refresh_interval', '86400', '推荐结果刷新间隔（秒），默认1天'),
    ('upload_max_size', '10485760', '上传文件大小限制（字节），默认10MB')
ON DUPLICATE KEY UPDATE `config_value` = VALUES(`config_value`);

-- 优惠券示例（discount_rule 格式与 CouponService 解析逻辑一致：{threshold, discount}）
INSERT IGNORE INTO `coupon` (`name`, `type`, `discount_rule`, `stock`, `received_count`, `valid_from`, `valid_to`, `create_time`)
VALUES
    ('新人立减10元', 1, '{"threshold":0,"discount":10}', 1000, 0, NOW(), DATE_ADD(NOW(), INTERVAL 30 DAY), NOW()),
    ('满200减20', 2, '{"threshold":200,"discount":20}', 500, 0, NOW(), DATE_ADD(NOW(), INTERVAL 30 DAY), NOW());

-- 注意（审计修复 P1-17）：本文件不创建店铺，因此不再插入 shop_id=1 的运费模板与促销活动。
-- 原来那几条 INSERT 会写入指向不存在店铺的孤儿数据（运费模板/促销 归属店铺为空），
-- 导致商家端运费模板页、首页活动展示出现脏数据。
-- 需要含店铺/商品的完整演示数据，请改用 backend/scripts/seed-test-data.sql
-- （scripts/reset-demo.sh 默认已切到该文件）。

-- C-4 物流公司字典种子数据
INSERT IGNORE INTO `logistics_company` (`name`, `code`, `sort`, `status`) VALUES
    ('顺丰速运', 'SF', 1, 1),
    ('圆通速递', 'YTO', 2, 1),
    ('中通快递', 'ZTO', 3, 1),
    ('韵达快递', 'YD', 4, 1),
    ('邮政EMS', 'EMS', 5, 1);

-- C-1 积分商城商品种子数据
INSERT IGNORE INTO `points_goods` (`name`, `image`, `points_cost`, `stock`, `description`, `status`) VALUES
    ('定制帆布袋', NULL, 500, 100, '环保帆布袋，限量定制', 1),
    ('商城纪念徽章', NULL, 300, 200, '平台周年纪念徽章', 1),
    ('20元无门槛券', NULL, 2000, 50, '全平台通用优惠券（下单抵扣）', 1);
