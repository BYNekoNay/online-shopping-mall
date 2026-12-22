#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成完整演示种子数据 -> backend/scripts/seed-test-data.sql 与 scripts/init-data.sql

设计目标（docker compose up -d --build 后开箱即用）：
  * 5 大类 + 15 个二级分类，无空分类
  * 5 家营业店铺 + 1 家待审核店铺（跨店铺拆单、管理端审核演示）
  * 56 个商品（保留 100~112）+ 120+ SKU，含 3 个待审核、2 个已下架
  * 35 个消费者（含 user_tech / user_beauty / user_fashion / user_cross / user_cold / user_new）
  * 800~1000 条 user_behavior（5 个兴趣簇，保留未交互商品作为推荐命中空间）
  * 45~60 笔订单覆盖 status 0~7，含 order_item / payment / logistics / refund / review / points_record
  * 优惠券、促销、积分商城、曝光点击日志、搜索历史、页面日志、操作日志、预生成推荐结果

约束：
  * 表名/字段名/枚举值严格以 backend/src/main/resources/sql/V1__init_schema.sql 为准
  * 所有图片均为 /images/xxx 本地相对路径（脚本末尾做存在性校验，0 缺失）
  * 所有业务时间使用相对时间表达式（DATE_SUB/DATE_ADD + NOW()）
  * 固定随机种子 random.seed(2026)，结果可复现

用法：python scripts/generate_seed_data.py
  * backend/scripts/seed-test-data.sql：手动导入 / reset-demo.sh 兜底
  * scripts/init-data.sql：docker compose 初始化入口（04-admin.sql 挂载）自动执行 (#26)
"""
import json
import math
import os
import random
import re
import sys
from decimal import Decimal, ROUND_HALF_UP

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_SQL = os.path.join(ROOT, 'backend', 'scripts', 'seed-test-data.sql')
# #26：docker-compose.yml 将 scripts/init-data.sql 挂载为 MySQL 初始化入口 04-admin.sql
# （不改动 docker-compose.yml 红线），生成器同步写入两份完整演示种子
INIT_SQL = os.path.join(ROOT, 'scripts', 'init-data.sql')
IMG_DIR = os.path.join(ROOT, 'frontend', 'public', 'images')

random.seed(2026)

# ---------------------------------------------------------------- 密码哈希（与现有文档/脚本一致）
ADMIN_HASH = '$2a$10$UBi4W0ASv2kytcew8cYuqO.mCtIYMetRi3xlRwYItvSzDcEn8pYf6'  # Admin@2026
USER_HASH = '$2a$10$WvEVuxzCG5dhPoM7ZXN9cuKBo52OX7nySsVN/3/TiP0AKBD5NAt6u'   # Mall@2026

# ---------------------------------------------------------------- 分类（1~11 由 V1 建库脚本插入）
NEW_CATEGORIES = [
    (12, 3, '休闲零食', 1), (13, 3, '茶饮咖啡', 2), (14, 3, '粮油生鲜', 3),
    (15, 4, '小家电', 1), (16, 4, '家纺床品', 2), (17, 4, '收纳厨具', 3),
    (18, 5, '面部护肤', 1), (19, 5, '彩妆香氛', 2), (20, 5, '洗护个护', 3),
]
CAT_NAMES = {
    1: '电子产品', 2: '服装鞋帽', 3: '食品饮料', 4: '家居生活', 5: '美妆个护',
    6: '手机', 7: '电脑', 8: '耳机音箱', 9: '男装', 10: '女装', 11: '运动鞋',
    12: '休闲零食', 13: '茶饮咖啡', 14: '粮油生鲜', 15: '小家电', 16: '家纺床品',
    17: '收纳厨具', 18: '面部护肤', 19: '彩妆香氛', 20: '洗护个护',
}
# 兴趣簇 -> 二级分类
CLUSTERS = {
    'digital': [6, 7, 8],
    'fashion': [9, 10, 11],
    'food': [12, 13, 14],
    'home': [15, 16, 17],
    'beauty': [18, 19, 20],
}
CLUSTER_SHOP = {'digital': 1, 'fashion': 2, 'food': 3, 'home': 4, 'beauty': 5}

# ---------------------------------------------------------------- 店铺（5 营业 + 1 待审核）
SHOPS = [
    # id, merchant_user_id, name, logo, desc, level, status, contact, phone, license_no, license_img, reason
    (1, 40, '数码优选旗舰店', '/images/shop/shop1.png', '专注手机电脑与音频设备，官方正品，全国联保', 3, 1,
     '张数码', '13900000001', 'LIC20260001', '/images/license/digital.jpg', '主营数码电子'),
    (2, 41, '潮流服饰馆', '/images/shop/shop2.png', '男女装与运动鞋履当季上新，7 天无理由退换', 2, 1,
     '李时尚', '13900000002', 'LIC20260002', '/images/license/fashion.jpg', '主营服装鞋帽'),
    (3, 42, '舌尖美食铺', '/images/shop/shop3.png', '休闲零食、茶饮咖啡与粮油生鲜，冷链直发', 2, 1,
     '王美食', '13900000003', 'LIC20260003', '/images/license/food.jpg', '主营食品饮料'),
    (4, 43, '品质家居生活馆', '/images/shop/shop4.png', '小家电、家纺床品与收纳厨具一站式购齐', 2, 1,
     '赵家居', '13900000004', 'LIC20260004', '/images/license/home.jpg', '主营家居生活'),
    (5, 44, '美妆护肤专营店', '/images/shop/shop5.png', '面部护肤、彩妆香氛与洗护个护，专柜同款', 3, 1,
     '孙美妆', '13900000005', 'LIC20260005', '/images/license/beauty.jpg', '主营美妆个护'),
    (6, 45, '待审核入驻店铺', '/images/shop/shop6.png', '新入驻商家，等待平台审核', 1, 0,
     '周新店', '13900000006', 'LIC20260006', '/images/license/pending.jpg', '申请入驻主营数码配件'),
]

# ---------------------------------------------------------------- 商品
# (id, shop, cat, name, price, orig, stock, sales, status, detail, [(spec_json, price, stock), ...])
PRODUCTS = [
    # ---- 保留原有 100~112（category_id 全部指向二级分类） ----
    (100, 1, 7, 'Laptop Pro 15 高性能笔记本', 5999.00, 6999.00, 100, 50, 1,
     '15.6 英寸 4K 高色域屏，酷睿 i9-13900H 处理器，32GB 内存 + 1TB 固态硬盘，整机一年质保。',
     [('{"颜色":"深空灰","存储":"512GB"}', 5999.00, 50), ('{"颜色":"银色","存储":"1TB"}', 6999.00, 30)]),
    (101, 1, 7, 'Laptop Air 14 轻薄办公本', 4299.00, 4999.00, 80, 30, 1,
     '14 英寸 2.5K 屏，整机重量 1.28kg，i7-1360P + 16GB + 512GB，办公学习长续航。',
     [('{"颜色":"深空灰","存储":"512GB"}', 4799.00, 40), ('{"颜色":"金色","存储":"256GB"}', 4299.00, 40)]),
    (102, 1, 7, 'Tablet Pro 12.9 平板电脑', 5499.00, 6499.00, 60, 25, 1,
     '12.9 英寸全面屏，M2 芯片，256GB Wi-Fi 版，支持手写笔与磁吸键盘。',
     [('{"版本":"Wi-Fi 256GB","颜色":"深空灰"}', 5499.00, 35), ('{"版本":"5G 512GB","颜色":"银色"}', 6499.00, 25)]),
    (103, 1, 8, '降噪蓝牙耳机 ANC Pro', 899.00, 1299.00, 200, 120, 1,
     '主动降噪 40dB，蓝牙 5.3 稳定连接，单次续航 30 小时，支持通透模式。',
     [('{"颜色":"黑色"}', 899.00, 120), ('{"颜色":"白色"}', 899.00, 80)]),
    (104, 1, 8, '智能蓝牙音箱 SoundPlus', 299.00, 399.00, 150, 60, 1,
     '360° 环绕立体声，内置语音助手，IPX7 防水，户外露营也能用。',
     [('{"颜色":"黑色"}', 299.00, 90), ('{"颜色":"蓝色"}', 299.00, 60)]),
    (105, 1, 6, '旗舰手机 X1 5G', 3999.00, 4599.00, 50, 80, 1,
     '骁龙 8Gen3 处理器，12GB+256GB，5000mAh 电池 + 120W 快充，2K 高刷屏。',
     [('{"颜色":"黑色","存储":"256GB"}', 3999.00, 30), ('{"颜色":"蓝色","存储":"512GB"}', 4599.00, 20)]),
    (106, 1, 6, '性价比手机 Lite 5G', 1999.00, 2299.00, 120, 150, 1,
     '天玑 8200 处理器，8GB+128GB，4800mAh 电池 + 67W 快充，学生党首选。',
     [('{"颜色":"白色","存储":"128GB"}', 1999.00, 70), ('{"颜色":"黑色","存储":"256GB"}', 2299.00, 50)]),
    (107, 2, 9, '纯棉经典圆领T恤', 99.00, 159.00, 500, 300, 1,
     '100% 新疆长绒棉，透气吸汗不易变形，多色多码可选。',
     [('{"尺码":"M","颜色":"白色"}', 99.00, 200), ('{"尺码":"L","颜色":"白色"}', 99.00, 150),
      ('{"尺码":"XL","颜色":"黑色"}', 109.00, 100)]),
    (108, 2, 9, '修身弹力牛仔裤', 199.00, 299.00, 200, 100, 1,
     '四面弹面料，修身不紧绷，经典五袋款水洗工艺。',
     [('{"尺码":"29","颜色":"深蓝"}', 199.00, 80), ('{"尺码":"30","颜色":"深蓝"}', 199.00, 120)]),
    (109, 2, 10, '碎花连衣裙 夏季新款', 259.00, 399.00, 80, 60, 1,
     '轻盈雪纺面料，碎花印花，收腰显瘦，度假通勤两穿。',
     [('{"尺码":"S","颜色":"碎花白"}', 259.00, 30), ('{"尺码":"M","颜色":"碎花蓝"}', 259.00, 50)]),
    (110, 2, 11, '休闲百搭运动鞋', 359.00, 499.00, 100, 90, 1,
     '透气网面鞋身，EVA 缓震中底，日常通勤与轻度运动皆宜。',
     [('{"尺码":"40","颜色":"白色"}', 359.00, 50), ('{"尺码":"41","颜色":"白色"}', 359.00, 50)]),
    (111, 2, 9, '男士休闲夹克外套', 299.00, 459.00, 60, 40, 1,
     '春秋薄款防风面料，立体剪裁，简约百搭。',
     [('{"尺码":"L","颜色":"卡其"}', 299.00, 30), ('{"尺码":"XL","颜色":"黑色"}', 299.00, 30)]),
    (112, 2, 11, '专业缓震跑步鞋', 499.00, 699.00, 70, 55, 1,
     '全掌气垫中底，透气飞织鞋面，长距离跑步更护膝。',
     [('{"尺码":"40","颜色":"荧光绿"}', 499.00, 35), ('{"尺码":"42","颜色":"黑色"}', 499.00, 35)]),

    # ---- 新增 113~155 ----
    (113, 1, 6, '超长续航5G手机 Note20', 1599.00, 1899.00, 90, 110, 1,
     '6000mAh 超大电池，轻度使用两天一充，6.6 英寸护眼屏。',
     [('{"颜色":"黑色","存储":"128GB"}', 1599.00, 50), ('{"颜色":"蓝色","存储":"256GB"}', 1799.00, 40)]),
    (114, 1, 6, '折叠屏旗舰手机 Fold X', 7999.00, 8999.00, 20, 15, 0,
     '7.8 英寸折叠主屏，骁龙旗舰平台，铰链 30 万次折叠寿命（当前已下架）。',
     [('{"颜色":"黑色","存储":"512GB"}', 7999.00, 10), ('{"颜色":"金色","存储":"1TB"}', 8999.00, 10)]),
    (115, 1, 8, '真无线运动耳机 Sport Air', 399.00, 599.00, 180, 95, 1,
     '入耳式稳固佩戴，IPX5 防汗，单次续航 8 小时，配合充电盒 32 小时。',
     [('{"颜色":"黑色"}', 399.00, 100), ('{"颜色":"红色"}', 399.00, 80)]),
    (116, 1, 8, '桌面HiFi音箱 Studio', 1299.00, 1699.00, 40, 28, 1,
     '双单元分频设计，支持蓝牙与光纤输入，木质箱体减少谐振。',
     [('{"颜色":"胡桃木"}', 1299.00, 20), ('{"颜色":"黑色"}', 1299.00, 20)]),
    (117, 2, 10, '法式复古衬衫连衣裙', 329.00, 499.00, 70, 45, 1,
     '醋酸缎面质感，珍珠扣点缀，优雅法式廓形。',
     [('{"尺码":"S","颜色":"米白"}', 329.00, 35), ('{"尺码":"M","颜色":"雾蓝"}', 329.00, 35)]),
    (118, 2, 10, '羊毛混纺针织开衫', 399.00, 599.00, 60, 38, 1,
     '含羊毛 30%，柔软亲肤不扎人，秋冬叠穿必备。',
     [('{"尺码":"M","颜色":"燕麦"}', 399.00, 30), ('{"尺码":"L","颜色":"焦糖"}', 399.00, 30)]),
    (119, 2, 11, '透气网面健步鞋', 259.00, 359.00, 120, 85, 1,
     '一体织网面透气，轻便回弹中底，长时间行走不累脚。',
     [('{"尺码":"40","颜色":"灰色"}', 259.00, 60), ('{"尺码":"41","颜色":"灰色"}', 259.00, 60)]),
    (120, 2, 11, '高帮帆布休闲鞋', 219.00, 299.00, 110, 70, 1,
     '加厚帆布鞋面，硫化鞋底耐磨，街头百搭款。',
     [('{"尺码":"40","颜色":"黑色"}', 219.00, 55), ('{"尺码":"42","颜色":"白色"}', 219.00, 55)]),
    (121, 3, 12, '每日坚果混合装 750g', 89.00, 129.00, 300, 420, 1,
     '巴旦木、腰果、核桃仁等 6 种坚果科学配比，独立小包锁鲜。',
     [('{"规格":"750g"}', 89.00, 180), ('{"规格":"1500g"}', 169.00, 120)]),
    (122, 3, 12, '手工现烤曲奇礼盒', 79.00, 99.00, 200, 260, 1,
     '黄油含量高，酥松不甜腻，节日送礼佳选。',
     [('{"规格":"400g"}', 79.00, 120), ('{"规格":"800g"}', 149.00, 80)]),
    (123, 3, 12, '靖江猪肉脯 200g', 45.00, 59.00, 400, 530, 1,
     '精选猪后腿肉，炭火烘烤，肉质紧实有嚼劲。',
     [('{"口味":"原味"}', 45.00, 200), ('{"口味":"蜜汁"}', 45.00, 200)]),
    (124, 3, 12, '低脂魔芋爽零食包', 29.00, 39.00, 500, 610, 2,
     '魔芋制成，低脂高纤，解馋不负担（待审核）。',
     [('{"口味":"麻辣"}', 29.00, 300), ('{"口味":"酸辣"}', 29.00, 200)]),
    (125, 3, 13, '高山乌龙茶 250g', 128.00, 168.00, 150, 180, 1,
     '海拔 1200 米茶园采摘，兰花香明显，回甘持久。',
     [('{"规格":"250g"}', 128.00, 90), ('{"规格":"500g"}', 238.00, 60)]),
    (126, 3, 13, '精品意式咖啡豆 500g', 89.00, 119.00, 220, 300, 1,
     '阿拉比卡与罗布斯塔拼配，油脂丰富，适合意式萃取。',
     [('{"烘焙度":"中度"}', 89.00, 120), ('{"烘焙度":"深度"}', 89.00, 100)]),
    (127, 3, 13, '桂花乌龙茶礼盒', 159.00, 199.00, 120, 140, 1,
     '金桂花与乌龙茶窨制，花香清雅，礼盒装送长辈体面。',
     [('{"规格":"300g"}', 159.00, 80), ('{"规格":"600g"}', 298.00, 40)]),
    (128, 3, 13, '冷萃咖啡液 12颗装', 69.00, 89.00, 260, 350, 1,
     '12 小时低温萃取，0 蔗糖，兑牛奶或气泡水都好喝。',
     [('{"口味":"经典"}', 69.00, 140), ('{"口味":"低因"}', 69.00, 120)]),
    (129, 3, 14, '五常有机大米 5kg', 99.00, 129.00, 180, 240, 1,
     '稻花香 2 号品种，一年一季，米饭油润清甜。',
     [('{"规格":"5kg"}', 99.00, 120), ('{"规格":"10kg"}', 189.00, 60)]),
    (130, 3, 14, '非转基因压榨花生油 5L', 139.00, 169.00, 140, 190, 1,
     '一级压榨工艺，保留花生原香，烟点高适合爆炒。',
     [('{"规格":"5L"}', 139.00, 100), ('{"规格":"2L"}', 59.00, 40)]),
    (131, 3, 14, '有机蔬菜礼盒 6kg', 79.00, 99.00, 90, 120, 1,
     '当日采摘冷链直发，12 种时令蔬菜组合。',
     [('{"规格":"6kg"}', 79.00, 60), ('{"规格":"9kg"}', 119.00, 30)]),
    (132, 3, 14, '深海虾仁 500g 冷冻', 119.00, 149.00, 100, 135, 0,
     '去虾线净虾仁，急冻锁鲜，烹饪免处理（当前已下架）。',
     [('{"规格":"500g"}', 119.00, 70), ('{"规格":"1kg"}', 228.00, 30)]),
    (133, 4, 15, '多功能破壁料理机', 399.00, 599.00, 80, 95, 1,
     '大功率电机干湿两用，可打豆浆、米糊与果昔，一键自清洁。',
     [('{"容量":"1.5L","颜色":"白色"}', 399.00, 50), ('{"容量":"2L","颜色":"黑色"}', 499.00, 30)]),
    (134, 4, 15, '智能电饭煲 4L', 299.00, 399.00, 120, 150, 1,
     'IH 电磁加热，24 小时预约，柴火饭工艺还原米饭香气。',
     [('{"容量":"3L"}', 299.00, 70), ('{"容量":"4L"}', 349.00, 50)]),
    (135, 4, 15, '便携式榨汁杯', 89.00, 129.00, 200, 260, 1,
     'USB 充电无线榨汁，350ml 随行杯，办公室也能喝鲜榨。',
     [('{"颜色":"粉色"}', 89.00, 100), ('{"颜色":"蓝色"}', 89.00, 100)]),
    (136, 4, 15, '空气炸锅 5L', 349.00, 499.00, 90, 110, 1,
     '360° 热风循环无油烹饪，5L 大容量，可视窗口随时观察。',
     [('{"容量":"5L"}', 349.00, 60), ('{"容量":"7L"}', 449.00, 30)]),
    (137, 4, 16, '纯棉四件套 1.8m床', 299.00, 399.00, 100, 130, 1,
     '60 支长绒棉贡缎工艺，亲肤透气不起球。',
     [('{"尺寸":"1.5m","颜色":"浅灰"}', 299.00, 50), ('{"尺寸":"1.8m","颜色":"雾蓝"}', 329.00, 50)]),
    (138, 4, 16, '鹅绒羽绒被 2000g', 899.00, 1299.00, 40, 30, 2,
     '90% 白鹅绒填充，蓬松保暖，被壳防钻绒处理（待审核）。',
     [('{"尺寸":"1.5m"}', 899.00, 20), ('{"尺寸":"1.8m"}', 1099.00, 20)]),
    (139, 4, 16, '记忆棉护颈枕', 129.00, 199.00, 200, 240, 1,
     '慢回弹记忆棉贴合颈椎曲线，分区支撑改善睡眠。',
     [('{"高度":"低枕"}', 129.00, 100), ('{"高度":"高枕"}', 139.00, 100)]),
    (140, 4, 16, '珊瑚绒毛毯 200x230', 159.00, 219.00, 150, 180, 1,
     '加厚珊瑚绒不掉毛，沙发午睡与空调房必备。',
     [('{"颜色":"米白"}', 159.00, 80), ('{"颜色":"灰色"}', 159.00, 70)]),
    (141, 4, 17, '不锈钢锅具三件套', 399.00, 599.00, 70, 85, 1,
     '食品级 304 不锈钢，导热均匀，燃气灶与电磁炉通用。',
     [('{"套装":"三件套"}', 399.00, 50), ('{"套装":"五件套"}', 599.00, 20)]),
    (142, 4, 17, '真空收纳袋 6件装', 59.00, 89.00, 300, 360, 1,
     '抽气压缩节省 75% 空间，防潮防尘，换季衣物收纳神器。',
     [('{"规格":"6件装"}', 59.00, 180), ('{"规格":"12件装"}', 99.00, 120)]),
    (143, 4, 17, '厨房置物架 三层', 129.00, 169.00, 160, 190, 1,
     '碳钢承重 50kg，免打孔安装，沥水通风不积水。',
     [('{"层数":"三层"}', 129.00, 100), ('{"层数":"四层"}', 169.00, 60)]),
    (144, 4, 17, '陶瓷餐具 16件套', 199.00, 299.00, 90, 110, 2,
     '釉下彩高温烧制，微波炉洗碗机可用，一家人够用（待审核）。',
     [('{"套装":"16件套"}', 199.00, 60), ('{"套装":"24件套"}', 299.00, 30)]),
    (145, 5, 18, '玻尿酸补水面膜 20片', 79.00, 119.00, 400, 560, 1,
     '三重玻尿酸补水，蚕丝膜布服帖，敷后水润不黏腻。',
     [('{"规格":"20片"}', 79.00, 250), ('{"规格":"40片"}', 149.00, 150)]),
    (146, 5, 18, '烟酰胺焕亮精华 30ml', 199.00, 299.00, 150, 210, 1,
     '5% 烟酰胺温和提亮，质地清爽好吸收。',
     [('{"规格":"30ml"}', 199.00, 90), ('{"规格":"50ml"}', 299.00, 60)]),
    (147, 5, 18, '温和氨基酸洁面乳', 69.00, 99.00, 300, 380, 1,
     '氨基酸表活体系，泡沫绵密，洗后不紧绷，敏感肌可用。',
     [('{"规格":"120g"}', 69.00, 180), ('{"规格":"240g"}', 119.00, 120)]),
    (148, 5, 18, '神经酰胺修护面霜', 259.00, 359.00, 120, 160, 1,
     '三重神经酰胺修护屏障，滋润不油腻，换季维稳。',
     [('{"规格":"50g"}', 259.00, 80), ('{"规格":"100g"}', 459.00, 40)]),
    (149, 5, 19, '丝绒雾面口红', 129.00, 179.00, 250, 320, 1,
     '丝绒雾面质地不拔干，显色持久，6 小时不易沾杯。',
     [('{"色号":"#01豆沙"}', 129.00, 130), ('{"色号":"#02正红"}', 129.00, 120)]),
    (150, 5, 19, '持妆粉底液 30ml', 239.00, 329.00, 110, 140, 1,
     '24 小时持妆，控油遮瑕，自然不假面。',
     [('{"色号":"象牙白"}', 239.00, 60), ('{"色号":"自然色"}', 239.00, 50)]),
    (151, 5, 19, '淡香水 50ml', 359.00, 499.00, 80, 95, 1,
     '前调花果后调木质，留香 6 小时，通勤约会两相宜。',
     [('{"香调":"花果"}', 359.00, 45), ('{"香调":"木质"}', 359.00, 35)]),
    (152, 5, 19, '大地色眼影盘 9色', 149.00, 199.00, 180, 230, 1,
     '大地色系日常百搭，粉质细腻不飞粉。',
     [('{"规格":"9色"}', 149.00, 120), ('{"规格":"12色"}', 189.00, 60)]),
    (153, 5, 20, '氨基酸控油洗发水 500ml', 69.00, 99.00, 320, 410, 1,
     '控油蓬松配方，无硅油，敏感头皮也能用。',
     [('{"规格":"500ml"}', 69.00, 200), ('{"规格":"1000ml"}', 119.00, 120)]),
    (154, 5, 20, '电动声波牙刷', 199.00, 299.00, 140, 170, 1,
     '每分钟 38000 次声波震动，5 种清洁模式，续航 30 天。',
     [('{"颜色":"白色"}', 199.00, 80), ('{"颜色":"黑色"}', 199.00, 60)]),
    (155, 5, 20, '精油香氛沐浴露 500ml', 89.00, 129.00, 260, 300, 1,
     '植物精油添加，泡沫细腻，冲洗后留香自然。',
     [('{"香型":"樱花"}', 89.00, 140), ('{"香型":"雪松"}', 89.00, 120)]),
]

# 部分商品追加第三个规格，保证 SKU 总数 120+
EXTRA_SKUS = {
    103: ('{"颜色":"蓝色"}', 899.00, 60),
    104: ('{"颜色":"白色"}', 299.00, 40),
    105: ('{"颜色":"白色","存储":"256GB"}', 3999.00, 20),
    109: ('{"尺码":"L","颜色":"碎花白"}', 269.00, 20),
    110: ('{"尺码":"42","颜色":"黑色"}', 359.00, 30),
    112: ('{"尺码":"41","颜色":"白色"}', 499.00, 25),
    115: ('{"颜色":"白色"}', 399.00, 50),
    119: ('{"尺码":"42","颜色":"灰色"}', 259.00, 40),
    120: ('{"尺码":"41","颜色":"黑色"}', 219.00, 45),
    135: ('{"颜色":"白色"}', 89.00, 60),
    145: ('{"规格":"60片"}', 199.00, 80),
    149: ('{"色号":"#03橘棕"}', 129.00, 90),
}

# ---------------------------------------------------------------- 用户
# 消费者 id 2..36（35 人），商家 40..45，管理员 1
CONSUMERS = [
    # id, username, nickname, clusters, special
    (2, 'user1', '小明', ['digital'], None),
    (3, 'user2', '小红', ['fashion'], None),
    (4, 'user3', '小刚', ['digital'], None),
    (5, 'user4', '小丽', ['fashion'], None),
    (6, 'user5', '小华', ['food'], None),
    (7, 'user6', '小强', ['digital'], None),
    (8, 'user7', '小芳', ['home'], None),
    (9, 'user8', '小军', ['beauty'], None),
    (10, 'user9', '小张', ['food'], None),
    (11, 'user10', '小李', ['fashion'], None),
    (12, 'user11', '小王', ['home'], None),
    (13, 'user12', '小赵', ['beauty'], None),
    (14, 'user13', '小孙', ['digital'], None),
    (15, 'user14', '小周', ['food'], None),
    (16, 'testuser', '测试用户', ['home'], None),
    (17, 'user_tech', '数码极客', ['digital'], 'demo'),
    (18, 'user_beauty', '美妆达人', ['beauty'], 'demo'),
    (19, 'user_fashion', '穿搭控', ['fashion'], 'demo'),
    (20, 'user_cross', '跨界玩家', ['digital', 'home'], 'demo'),
    (21, 'user_cold', '冷启动用户', ['digital'], 'cold'),
    (22, 'user_new', '纯新用户', [], 'new'),
    (23, 'user15', '小吴', ['beauty'], None),
    (24, 'user16', '小郑', ['digital'], None),
    (25, 'user17', '小冯', ['fashion'], None),
    (26, 'user18', '小陈', ['food'], None),
    (27, 'user19', '小褚', ['home'], None),
    (28, 'user20', '小卫', ['beauty'], None),
    (29, 'user21', '小蒋', ['digital'], None),
    (30, 'user22', '小沈', ['fashion'], None),
    (31, 'user23', '小韩', ['food'], None),
    (32, 'user24', '小杨', ['home'], None),
    (33, 'user25', '小朱', ['beauty'], None),
    (34, 'user26', '小秦', ['digital'], None),
    (35, 'user27', '小尤', ['fashion'], None),
    (36, 'user28', '小许', ['food'], None),
]

MERCHANTS = [
    (40, 'merchant_digital', '数码商家'),
    (41, 'merchant_fashion', '服饰商家'),
    (42, 'merchant_food', '美食商家'),
    (43, 'merchant_home', '家居商家'),
    (44, 'merchant_beauty', '美妆商家'),
    (45, 'merchant_pending', '待审核商家'),
]

ADDRESS_POOL = [
    ('广东省', '深圳市', '南山区', '科技园南路88号创新大厦B座12楼'),
    ('北京市', '北京市', '海淀区', '中关村大街1号黄庄小区3号楼2单元501'),
    ('上海市', '上海市', '浦东新区', '陆家嘴金融中心A座2501室'),
    ('浙江省', '杭州市', '西湖区', '文三路478号华星科技大厦8楼'),
    ('四川省', '成都市', '高新区', '天府大道中段1号软件园C区7栋'),
    ('湖北省', '武汉市', '洪山区', '珞喻路1037号华中科技大学主校区'),
    ('江苏省', '南京市', '鼓楼区', '中山北路200号南京工业大学'),
    ('广东省', '广州市', '天河区', '天河路580号太古汇广场'),
    ('陕西省', '西安市', '雁塔区', '科技路38号高新国际广场6层'),
    ('山东省', '青岛市', '市南区', '香港中路76号海景大厦15层'),
    ('福建省', '厦门市', '思明区', '软件园二期望海路39号'),
    ('湖南省', '长沙市', '岳麓区', '麓山南路932号大学城'),
]

SEARCH_KEYWORDS = ['手机', '笔记本', '蓝牙耳机', '连衣裙', '运动鞋', '坚果', '咖啡', '大米',
                   '电饭煲', '四件套', '面膜', '口红', '洗发水', '破壁机', '羽绒服', 'T恤']

REVIEW_GOOD = [
    '质量很好，和描述一致，物流也很快，值得推荐！',
    '包装严实，做工精细，用了一周非常满意，会回购。',
    '性价比很高，同价位里算是很能打的了，好评。',
    '客服态度好，发货速度快，东西正品有保障。',
    '颜值高又实用，家里人都说不错，推荐给朋友了。',
    '第二次购买了，一如既往地稳定，没有失望。',
]
REVIEW_MID = [
    '整体还行，就是快递外包装有点压扁，好在东西没事。',
    '东西不错，但颜色比图片略深一点，介意的慎拍。',
    '质量对得起价格，细节处理一般，习惯性好评。',
    '用了几天，中规中矩，没有特别惊艳的地方。',
]

OPERATION_LOGS = [
    (1, 3, '审核店铺入驻申请', 'shop:6'),
    (1, 3, '审核商品上架申请', 'product:124'),
    (1, 3, '审核商品上架申请', 'product:138'),
    (1, 3, '审核商品上架申请', 'product:144'),
    (1, 3, '更新系统配置', 'site_name'),
    (1, 3, '手动触发推荐刷新', 'recommend'),
    (40, 2, '新增商品', 'product:113'),
    (40, 2, '修改商品库存', 'product:100'),
    (41, 2, '发货订单', 'order'),
    (42, 2, '新增优惠券', 'coupon'),
    (43, 2, '处理退款申请', 'refund'),
    (44, 2, '创建促销活动', 'promotion'),
]


# ---------------------------------------------------------------- 工具函数
def q(text):
    """SQL 字符串字面量转义"""
    if text is None:
        return 'NULL'
    return "'" + str(text).replace('\\', '\\\\').replace("'", "''") + "'"


def ago(days=0, hours=0, minutes=0):
    """相对过去时间表达式"""
    total = days * 1440 + hours * 60 + minutes
    if total <= 0:
        return 'NOW()'
    if total % 1440 == 0:
        return 'DATE_SUB(NOW(), INTERVAL %d DAY)' % (total // 1440)
    if total % 60 == 0:
        return 'DATE_SUB(NOW(), INTERVAL %d HOUR)' % (total // 60)
    return 'DATE_SUB(NOW(), INTERVAL %d MINUTE)' % total


def ahead(days=0, hours=0):
    total = days * 1440 + hours * 60
    if total <= 0:
        return 'NOW()'
    if total % 1440 == 0:
        return 'DATE_ADD(NOW(), INTERVAL %d DAY)' % (total // 1440)
    return 'DATE_ADD(NOW(), INTERVAL %d HOUR)' % (total // 60)


def money(v):
    return '%.2f' % round(float(v), 2)


SCHEMA_SQL = os.path.join(ROOT, 'backend', 'src', 'main', 'resources', 'sql', 'V1__init_schema.sql')


def parse_schema(path):
    """从 V1__init_schema.sql 解析 表 -> 字段集合，用于禁止编造字段的静态校验"""
    with open(path, encoding='utf-8') as f:
        text = f.read()
    schema = {}
    for m in re.finditer(r'CREATE TABLE (?:IF NOT EXISTS )?`(\w+)`\s*\((.*?)\n\) ENGINE', text, re.S):
        table, body = m.group(1), m.group(2)
        schema[table] = set(re.findall(r'^\s*`(\w+)`\s+[A-Za-z]', body, re.M))
    return schema


def split_top_level(text):
    """按顶层逗号切分（忽略字符串与括号内的逗号）"""
    parts, buf, depth, in_str, i = [], '', 0, False, 0
    while i < len(text):
        ch = text[i]
        if in_str:
            if ch == '\\':
                buf += text[i:i + 2]
                i += 2
                continue
            if ch == "'":
                if i + 1 < len(text) and text[i + 1] == "'":
                    buf += "''"
                    i += 2
                    continue
                in_str = False
            buf += ch
        else:
            if ch == "'":
                in_str = True
                buf += ch
            elif ch == '(':
                depth += 1
                buf += ch
            elif ch == ')':
                depth -= 1
                buf += ch
            elif ch == ',' and depth == 0:
                parts.append(buf.strip())
                buf = ''
            else:
                buf += ch
        i += 1
    if buf.strip():
        parts.append(buf.strip())
    return parts


def verify_sql(sql, schema):
    """静态校验：表存在、字段存在、每行值个数与列数一致"""
    problems = []
    checked = 0
    pattern = re.compile(r'INSERT (?:IGNORE )?INTO `(\w+)`\s*\(([^)]*)\)\s*VALUES\s*(.*?);\n', re.S)
    for m in pattern.finditer(sql):
        checked += 1
        table, col_text, values_text = m.group(1), m.group(2), m.group(3)
        cols = [c.strip().strip('`') for c in col_text.split(',') if c.strip()]
        if table not in schema:
            problems.append('表 %s 不存在于 V1__init_schema.sql' % table)
            continue
        unknown = [c for c in cols if c not in schema[table]]
        if unknown:
            problems.append('表 %s 出现未定义字段: %s' % (table, ','.join(unknown)))
        rows = [r.strip() for r in split_top_level(values_text) if r.strip()]
        for idx, row in enumerate(rows, start=1):
            if not (row.startswith('(') and row.endswith(')')):
                problems.append('表 %s 第 %d 行格式异常' % (table, idx))
                continue
            values = split_top_level(row[1:-1])
            if len(values) != len(cols):
                problems.append('表 %s 第 %d 行列数不匹配：列 %d / 值 %d'
                                % (table, idx, len(cols), len(values)))
    return problems, checked


def normalize_products():
    """审计修复（P1-16③）：让 product 的标价/库存与 SKU 保持一致。

    * 有 SKU 的商品：price = min(sku.price)，stock = sum(sku.stock)
      （原来 14 个商品出现"商品库存 100 但两个 SKU 合计 140"的矛盾，
       商品 130 更是标价高于最低规格价，详情页切换规格后价格倒挂）；
    * 若标价仍不低于原价，自动抬高原价，保证"原价 > 现价"的展示语义。
    """
    normalized = []
    for p in PRODUCTS:
        specs = list(p[10])
        if p[0] in EXTRA_SKUS:
            specs.append(EXTRA_SKUS[p[0]])
        price = p[4]
        original = p[5]
        stock = p[6]
        if specs:
            stock = sum(int(s[2]) for s in specs)
            price = min(s[1] for s in specs)
            if original is None or float(original) <= float(price):
                original = round(float(price) * 1.2, 2)
        normalized.append((p[0], p[1], p[2], p[3], price, original, stock,
                           p[7], p[8], p[9], p[10]))
    return normalized


def build():
    lines = []
    w = lines.append
    products = normalize_products()

    # ---------------- 索引准备 ----------------
    product_by_id = {p[0]: p for p in products}
    online_by_cluster = {c: [] for c in CLUSTERS}
    for p in products:
        if p[8] != 1:
            continue
        for cname, cats in CLUSTERS.items():
            if p[2] in cats:
                online_by_cluster[cname].append(p[0])
    for c in online_by_cluster:
        online_by_cluster[c].sort()

    # ---------------- SKU ----------------
    sku_rows = []          # (id, product_id, spec_json, price, stock, image)
    skus_of_product = {}
    sku_id = 0
    for p in products:
        ids = []
        specs = list(p[10])
        if p[0] in EXTRA_SKUS:
            specs.append(EXTRA_SKUS[p[0]])
        for spec_json, price, stock in specs:
            sku_id += 1
            sku_rows.append((sku_id, p[0], spec_json, price, stock, '/images/p%d.jpg' % p[0]))
            ids.append(sku_id)
        skus_of_product[p[0]] = ids

    # ---------------- 用户 ----------------
    user_rows = [(1, 'admin', ADMIN_HASH, '管理员', None, None, 3, 1, 0)]
    for uid, uname, nick, clusters, special in CONSUMERS:
        user_rows.append((uid, uname, USER_HASH, nick,
                          '138%08d' % (uid,), '%s@mall-demo.cn' % uname, 1, 1, 0))
    for uid, uname, nick in MERCHANTS:
        user_rows.append((uid, uname, USER_HASH, nick,
                          '139%08d' % (uid,), '%s@mall-demo.cn' % uname, 2, 1, 0))

    consumer_ids = [c[0] for c in CONSUMERS]
    cluster_of = {c[0]: c[3] for c in CONSUMERS}
    special_of = {c[0]: c[4] for c in CONSUMERS}

    # ---------------- 保留未交互商品（推荐命中空间） ----------------
    reserved = {}   # user -> set(product_id)
    allowed = {}    # user -> set(product_id)
    for uid, uname, nick, clusters, special in CONSUMERS:
        res, allow = set(), set()
        for cname in clusters:
            pool = online_by_cluster[cname]
            keep = min(len(pool) // 2, 5 if len(pool) >= 10 else 4)
            keep = max(keep, 4)
            kept = set(random.sample(pool, keep))
            res |= kept
            allow |= (set(pool) - kept)
        reserved[uid] = res
        allowed[uid] = allow

    # ---------------- 地址 ----------------
    address_rows = []
    addr_id = 0
    for idx, uid in enumerate(consumer_ids):
        addr_id += 1
        prov, city, dist, detail = ADDRESS_POOL[idx % len(ADDRESS_POOL)]
        nick = [c[2] for c in CONSUMERS if c[0] == uid][0]
        address_rows.append((addr_id, uid, nick, '138%08d' % uid, prov, city, dist, detail, 1))
    # 演示账号 user_tech 追加第二个地址
    addr_id += 1
    address_rows.append((addr_id, 17, '数码极客', '13800000017', '浙江省', '杭州市', '滨江区',
                         '网商路699号互联网小镇3号楼', 0))
    addr_of_user = {}
    for a in address_rows:
        addr_of_user.setdefault(a[1], a)

    # ---------------- 促销（全部 SHOP 级：后端 validatePromotion 仅支持 SHOP） ----------------
    # 审计修复（P1-16②）：原 2 条 GLOBAL 促销违反后端约束（scope 仅 SHOP + scopeId 必填），
    # 管理端编辑/新建会被 400 拒绝，促销计价也永远匹配不到；现全部绑定有效营业店铺（1~5）。
    # #21：提前定义供订单种子按在售活动取最大优惠，与计价代码保持一致。
    gift_product = 145
    gift_sku = skus_of_product[gift_product][0]
    promotions = [
        ('数码店新人专享 满99减10', 2, '{"threshold":99,"reduce":10}', 'SHOP', 1,
         ago(days=10), ahead(days=20), 1),
        ('美妆店限时 满299减30', 2, '{"threshold":299,"reduce":30}', 'SHOP', 5,
         ago(days=5), ahead(days=15), 1),
        ('数码店满1000减100', 2, '{"threshold":1000,"reduce":100}', 'SHOP', 1,
         ago(days=7), ahead(days=23), 1),
        ('服饰店满200减30', 2, '{"threshold":200,"reduce":30}', 'SHOP', 2,
         ago(days=7), ahead(days=23), 1),
        ('美妆店满199送面膜', 3,
         '{"threshold":199,"giftProductId":%d,"giftSkuId":%d,"giftQuantity":1}' % (gift_product, gift_sku),
         'SHOP', 5, ago(days=3), ahead(days=27), 1),
        ('已结束 数码8折活动', 1, '{"discountPercent":0.8}', 'SHOP', 1,
         ago(days=40), ago(days=10), 0),
    ]

    # #21：运费模板参数（与下方 freight_template 输出保持同一份数据）
    freight_threshold = {1: 4999.00, 2: 199.00, 3: 99.00, 4: 199.00, 5: 199.00, 6: 199.00}
    freight_default = {1: 12.00, 2: 10.00, 3: 8.00, 4: 10.00, 5: 10.00, 6: 10.00}
    freight_region_fee = {'华东': 8.0, '华南': 10.0, '华北': 10.0, '华中': 10.0,
                          '西南': 12.0, '西北': 15.0, '东北': 15.0, '港澳台': 30.0}
    province_region = {
        '北京': '华北', '天津': '华北', '河北': '华北', '山西': '华北', '内蒙古': '华北',
        '上海': '华东', '江苏': '华东', '浙江': '华东', '安徽': '华东', '福建': '华东',
        '江西': '华东', '山东': '华东', '广东': '华南', '广西': '华南', '海南': '华南',
        '河南': '华中', '湖北': '华中', '湖南': '华中', '重庆': '西南', '四川': '西南',
        '贵州': '西南', '云南': '西南', '西藏': '西南', '陕西': '西北', '甘肃': '西北',
        '青海': '西北', '宁夏': '西北', '新疆': '西北', '辽宁': '东北', '吉林': '东北',
        '黑龙江': '东北',
    }
    active_price_promos = []
    for p in promotions:
        if p[7] != 1 or p[1] != 2:
            continue
        rule = json.loads(p[2])
        active_price_promos.append((p[4], float(rule.get('threshold', 0)), float(rule.get('reduce', 0))))

    # ---------------- 订单 ----------------
    # #21：状态 3 已废弃，原 [3]*8 订单并入已完成(4)；不再生成非法状态
    status_plan = ([0] * 4 + [1] * 6 + [2] * 8 + [4] * 24 + [5] * 5 + [6] * 3 + [7] * 2)
    random.shuffle(status_plan)
    order_users = [uid for uid in consumer_ids if special_of[uid] != 'new' and special_of[uid] != 'cold']

    orders = []          # dict
    order_items = []     # dict
    payments = []
    logistics = []
    refunds = []
    reviews = []
    points_records = []
    behaviors = []       # (user_id, product_id, type, weight, time_expr)

    order_id = 0
    item_id = 0
    pay_id = 0
    lg_id = 0
    refund_id = 0
    review_id = 0
    pr_id = 0
    # #21：记录每个用券订单实际核销的券模板，稍后反向生成 user_coupon(status=1) 并绑定订单
    used_coupon_rows = []
    used_coupon_owner_keys = set()
    coupon_templates = {
        2: (200.0, 20.0, None),
        3: (500.0, 50.0, None),
        5: (300.0, 40.0, 2),
    }

    for idx, status in enumerate(status_plan):
        uid = random.choice(order_users)
        clusters = cluster_of[uid]
        cname = random.choice(clusters)
        shop_id = CLUSTER_SHOP[cname]
        pool = sorted(allowed[uid] & set(online_by_cluster[cname]))
        if not pool:
            pool = sorted(online_by_cluster[cname])
        k = random.randint(1, min(3, len(pool)))
        chosen = random.sample(pool, k)

        if status == 0:
            create_expr = 'NOW()'
            day_ago = 0
        elif status == 1:
            day_ago = random.randint(0, 2)
            create_expr = ago(days=day_ago, hours=random.randint(1, 20))
        else:
            raw_day_ago = random.randint(1, 29)
            raw_hour = random.randint(0, 20)
            # #31：已发货订单压到 3 天内，避免 OrderAutoConfirmTask 超 7 天自动确认收货抢跑演示
            day_ago = min(raw_day_ago, 3) if status == 2 else raw_day_ago
            create_expr = ago(days=day_ago, hours=raw_hour)

        order_id += 1
        goods = 0.0
        items = []
        for pid in chosen:
            prod = product_by_id[pid]
            sid = random.choice(skus_of_product[pid])
            sku_price = next(s[3] for s in sku_rows if s[0] == sid)
            sku_spec = next(s[2] for s in sku_rows if s[0] == sid)
            qty = random.randint(1, 3)
            item_id += 1
            goods += float(sku_price) * qty
            items.append({
                'id': item_id, 'order_id': order_id, 'product_id': pid, 'sku_id': sid,
                'spec': sku_spec,
                'name': prod[3], 'image': '/images/p%d.jpg' % pid,
                'price': float(sku_price), 'quantity': qty, 'is_gift': 0,
                'create': create_expr,
            })
        # #21：满赠活动与 OrderGroupProcessor 对齐——满 199 赠 1 件礼品行（is_gift=1，单价 0）
        for p in promotions:
            if p[7] != 1 or p[1] != 3:
                continue
            rule = json.loads(p[2])
            if p[4] == shop_id and goods >= float(rule.get('threshold', 0)):
                gp = int(rule['giftProductId'])
                gs = int(rule['giftSkuId'])
                gqty = int(rule.get('giftQuantity', 1))
                gspec = next((s[2] for s in sku_rows if s[0] == gs), None)
                item_id += 1
                items.append({
                    'id': item_id, 'order_id': order_id, 'product_id': gp, 'sku_id': gs,
                    'spec': gspec, 'name': product_by_id[gp][3],
                    'image': '/images/p%d.jpg' % gp,
                    'price': 0.0, 'quantity': gqty, 'is_gift': 1,
                    'create': create_expr,
                })
        addr = addr_of_user[uid]
        # #21：运费按店铺运费模板（满额门槛 + 收货省份大区价）计算
        prov_name = addr[4]
        prov_short = prov_name
        for suffix in ('壮族自治区', '回族自治区', '维吾尔自治区', '自治区', '特别行政区', '省', '市'):
            if prov_short.endswith(suffix) and len(prov_short) > len(suffix):
                prov_short = prov_short[:-len(suffix)]
                break
        threshold = freight_threshold[shop_id]
        if goods >= threshold:
            freight = 0.0
        else:
            region = province_region.get(prov_short)
            freight = freight_region_fee[region] if region else freight_default[shop_id]

        # #21：促销按在售有效活动取最大满减
        promo_discount = 0.0
        for p_shop, p_threshold, p_reduce in active_price_promos:
            if p_shop == shop_id and goods >= p_threshold:
                promo_discount = max(promo_discount, p_reduce)

        # #21：用券订单从真实券模板中选择满足门槛的一张，后续写入已核销 user_coupon
        coupon_discount = 0.0
        coupon_cid = None
        if status not in (0, 5) and random.random() < 0.25:
            candidates = []
            for cid, (c_threshold, c_discount, c_shop) in coupon_templates.items():
                if (uid, cid) in used_coupon_owner_keys:
                    continue
                if goods >= c_threshold and (c_shop is None or c_shop == shop_id):
                    candidates.append((c_discount, cid))
            if candidates:
                coupon_discount, coupon_cid = max(candidates)
                used_coupon_owner_keys.add((uid, coupon_cid))
        points_deduct = 0.0
        total = goods + freight
        discount = promo_discount + coupon_discount + points_deduct
        pay_amount = max(total - discount, 0.0)
        # 订单金额统一保留两位小数，避免浮点尾差
        goods = round(goods, 2)
        freight = round(freight, 2)
        promo_discount = round(promo_discount, 2)
        coupon_discount = round(coupon_discount, 2)
        points_deduct = round(points_deduct, 2)
        total = round(goods + freight, 2)
        discount = round(promo_discount + coupon_discount + points_deduct, 2)
        pay_amount = round(max(total - discount, 0.0), 2)
        snapshot = ('{"receiver":"%s","phone":"%s","province":"%s","city":"%s","district":"%s","detail":"%s"}'
                    % (addr[2], addr[3], addr[4], addr[5], addr[6], addr[7]))

        order_no = '2026%02d%02d%04d' % (random.randint(1, 12), random.randint(1, 28), order_id)
        paid = status not in (0, 5)
        pay_type = random.choice([1, 2]) if paid else None
        pay_expr = ago(days=max(day_ago, 0), hours=0, minutes=random.randint(5, 50)) if paid else None
        if coupon_cid is not None and pay_expr is not None:
            used_coupon_rows.append((uid, order_id, coupon_cid, coupon_discount,
                                     pay_expr, ago(days=day_ago + 7)))

        # #31：已完成订单回填 complete_time（支付后至少 1 天，且不晚于当前时间）
        complete_expr = ago(days=max(day_ago - 1, 0)) if status == 4 else None
        orders.append({
            'id': order_id, 'order_no': order_no, 'user_id': uid, 'shop_id': shop_id,
            'total': total, 'freight': freight, 'discount': discount,
            'promo': promo_discount, 'coupon': coupon_discount, 'points': points_deduct,
            'pay_amount': pay_amount, 'status': status, 'snapshot': snapshot,
            'pay_type': pay_type, 'pay_time': pay_expr, 'remark': '',
            'create': create_expr, 'complete': complete_expr, 'day_ago': day_ago,
        })
        order_items.extend(items)

        if paid:
            pay_id += 1
            payments.append({
                'id': pay_id, 'order_id': order_id, 'pay_no': 'PAY%s' % order_no,
                'amount': pay_amount, 'pay_type': pay_type, 'status': 1,
                'callback': pay_expr, 'create': pay_expr,
            })
            # #21：下单获取积分 1:1（HALF_UP），与 PointsService.settleEarn 一致
            earn_points = int(Decimal(str(pay_amount)).quantize(Decimal('1'), rounding=ROUND_HALF_UP))
            if earn_points > 0:
                pr_id += 1
                points_records.append({
                    'id': pr_id, 'user_id': uid, 'change': earn_points,
                    'actual': earn_points,
                    'type': 1, 'order_id': order_id, 'create': pay_expr,
                })

        if status in (2, 3, 4, 6, 7):
            lg_id += 1
            company, code = random.choice([('顺丰速运', 'SF'), ('圆通速递', 'YTO'),
                                           ('中通快递', 'ZTO'), ('韵达快递', 'YD')])
            lg_status = 0 if status == 2 else 2
            track = {0: '【%s】快件已发出，正在揽收' % addr[5],
                     2: '【%s】已签收，签收人：本人' % addr[5]}[lg_status]
            logistics.append({
                'id': lg_id, 'order_id': order_id, 'company': company, 'code': code,
                'tracking_no': '%s%010d' % (code, 1000000000 + order_id),
                'status': lg_status, 'track': track, 'create': pay_expr,
            })

        if status in (6, 7):
            refund_id += 1
            # #31：保留原 RNG 调用次数与范围，再将废弃状态 3 映射为 2，避免打乱后续行为/评估数据
            prev_choice = random.choice([2, 3, 4])
            prev_status = 2 if prev_choice == 3 else prev_choice
            # #31：待审核退款改为 NOW()-2h，避免 RefundTimeoutTask 72h 超时自动拒绝；
            # 已审核通过的退款单保持在支付后 1 天左右
            refund_create = ago(hours=2) if status == 6 else ago(days=max(day_ago - 1, 0), hours=2)
            refunds.append({
                'id': refund_id, 'order_id': order_id, 'order_item_id': None, 'type': 2,
                'reason': '商品与预期不符，申请退货退款', 'amount': pay_amount,
                # #21：废弃 status=3 双口径，已退款订单的退款单统一用 status=1（审核通过）
                'status': 0 if status == 6 else 1,
                'handle': None if status == 6 else '审核通过，款项已原路退回',
                'create': refund_create,
                # 第6批 P1-17：对齐 V4 的 refund.prev_order_status（申请退款前的订单状态快照）
                # #31：仅允许合法履约状态 1/2/4，兼容 RefundService.resolvePrevOrderStatus
                'prev_status': prev_status,
            })

        # 审计修复（P1-16①）：仅"已退款(status=7)"才产生积分扣回流水，且 type 统一为 3（扣回）。
        # 原实现把 status=6（待审核退款）也提前扣分，并错用 type=4，导致退款未通过就先扣用户积分。
        if status == 7:
            earn_points = int(Decimal(str(pay_amount)).quantize(Decimal('1'), rounding=ROUND_HALF_UP))
            if earn_points > 0:
                pr_id += 1
                points_records.append({
                    'id': pr_id, 'user_id': uid, 'change': -earn_points,
                    'actual': -earn_points,
                    'type': 3, 'order_id': order_id, 'create': ago(days=day_ago, hours=3),
                })

        # 购买行为（已支付订单）
        if paid and status != 7:
            for it in items:
                if it['is_gift']:
                    continue
                # P2 对齐线上 BehaviorService/RecommendCalculateService 权重口径：购买=5.00
                behaviors.append((uid, it['product_id'], 3, 5.00, create_expr))

        # 评价（已完成订单）
        if status == 4:
            for it in items:
                if random.random() < 0.75:
                    review_id += 1
                    rating = random.choice([5, 5, 5, 4, 4, 3])
                    content = random.choice(REVIEW_GOOD if rating >= 4 else REVIEW_MID)
                    reviews.append({
                        'id': review_id, 'order_item_id': it['id'], 'user_id': uid,
                        'product_id': it['product_id'], 'rating': rating, 'content': content,
                        'create': ago(days=max(day_ago - 1, 0), hours=random.randint(1, 12)),
                    })
                    # P2：仅好评（rating >= 4）写入评价行为（behavior_type=4），差评/中评不进推荐正反馈
                    if rating >= 4:
                        behaviors.append((uid, it['product_id'], 4, 4.00,
                                          ago(days=max(day_ago - 1, 0), hours=random.randint(1, 12))))

    # ---------------- 浏览 / 收藏行为（按兴趣簇聚集） ----------------
    for uid in consumer_ids:
        clusters = cluster_of[uid]
        special = special_of[uid]
        if special == 'new':
            continue
        if special == 'cold':
            # 冷启动用户：仅 2 条浏览记录，且不触碰保留的未交互商品
            pool = sorted(allowed[uid] & set(online_by_cluster['digital']))
            for pid in random.sample(pool, 2):
                behaviors.append((uid, pid, 1, 1.00, ago(days=random.randint(3, 20),
                                                         hours=random.randint(0, 20))))
            continue
        for cname in clusters:
            pool = sorted(allowed[uid] & set(online_by_cluster[cname]))
            if not pool:
                pool = sorted(online_by_cluster[cname])
            k = min(len(pool), random.randint(5, 8))
            for pid in random.sample(pool, k):
                for _ in range(random.randint(2, 4)):
                    behaviors.append((uid, pid, 1, 1.00,
                                      ago(days=random.randint(0, 29), hours=random.randint(0, 23))))
                if random.random() < 0.75:
                    # P2 对齐线上权重口径：收藏=3.00（原 2.00）
                    behaviors.append((uid, pid, 2, 3.00,
                                      ago(days=random.randint(0, 29), hours=random.randint(0, 23))))
        # 少量跨簇噪声（不影响本簇未交互空间）
        other = [c for c in CLUSTERS if c not in clusters]
        for cname in random.sample(other, min(2, len(other))):
            pool = sorted(online_by_cluster[cname])
            for pid in random.sample(pool, min(2, len(pool))):
                behaviors.append((uid, pid, 1, 1.00,
                                  ago(days=random.randint(5, 29), hours=random.randint(0, 23))))

    # ---------------- 购物车 ----------------
    cart_rows = []
    cart_seen = set()
    for uid in consumer_ids[:22]:
        if special_of[uid] == 'new':
            continue
        clusters = cluster_of[uid] or ['digital']
        cname = random.choice(clusters)
        pool = sorted(online_by_cluster[cname])
        for pid in random.sample(pool, min(2, len(pool))):
            sid = random.choice(skus_of_product[pid])
            if (uid, pid, sid) in cart_seen:
                continue
            cart_seen.add((uid, pid, sid))
            cart_rows.append((uid, pid, sid, random.randint(1, 2), random.choice([1, 1, 0])))

    # ---------------- 优惠券 ----------------
    coupons = [
        (1, '新人立减10元', 1, None, '{"threshold":0,"discount":10}', 1000, 180),
        (2, '满200减20元', 2, None, '{"threshold":200,"discount":20}', 500, 120),
        (3, '满500减50元', 2, None, '{"threshold":500,"discount":50}', 300, 60),
        (4, '电脑品类9折券', 3, 1, '{"threshold":100,"rate":0.9,"categoryId":7}', 200, 45),
        (5, '服饰店铺满300减40', 4, 2, '{"threshold":300,"discount":40}', 200, 50),
        # #24：积分商城兑换专用券（非新人券，绕开新人资格限制；使用门槛 0 实现无门槛）
        (6, '积分商城10元无门槛券', 2, None, '{"threshold":0,"discount":10}', 500, 60),
        (7, '积分商城店铺20元无门槛券', 4, 2, '{"threshold":0,"discount":20}', 500, 60),
    ]
    user_coupons = []
    uc_id = 0
    seen_uc = set()
    # #21：用券订单一一绑定已核销 user_coupon(status=1, related_order_id=订单)
    for uid, oid, cid, c_discount, use_expr, create_expr in used_coupon_rows:
        if (uid, cid) in seen_uc:
            continue
        seen_uc.add((uid, cid))
        uc_id += 1
        user_coupons.append((uc_id, uid, cid, 1, use_expr, oid, create_expr))
    for uid in consumer_ids[:20]:
        for cid in random.sample([1, 2, 3, 4, 5], random.randint(1, 2)):
            if (uid, cid) in seen_uc:
                continue
            seen_uc.add((uid, cid))
            uc_id += 1
            # 第6批 P1-17：先生成 create_time（相对现在的分钟偏移），use_time 必须严格晚于 create_time
            create_minutes = random.randint(600, 35 * 1440)
            create_expr = ago(minutes=create_minutes)
            user_coupons.append((uc_id, uid, cid, 0, None, None, create_expr))

    # P2：优惠券模板的 received_count 与 user_coupon 实际领取数保持一致（原为写死的 180/120/...）
    _received = {c[0]: 0 for c in coupons}
    for u in user_coupons:
        _received[u[2]] = _received.get(u[2], 0) + 1
    coupons = [c[:6] + (_received.get(c[0], 0),) for c in coupons]

    # ---------------- 积分商城 ----------------
    points_goods = [
        # (id, name, image, points_cost, stock, description, goods_type, coupon_id)
        (1, '10 元无门槛优惠券', '/images/p103.jpg', 500, 200, '兑换后自动发放至我的优惠券', 2, 6),
        (2, '定制帆布购物袋', '/images/p107.jpg', 800, 120, '加厚帆布，可重复使用', 1, None),
        (3, '精品挂耳咖啡 10 片装', '/images/p128.jpg', 1200, 80, '阿拉比卡豆烘焙', 1, None),
        (4, '不锈钢保温杯 500ml', '/images/p141.jpg', 1500, 60, '304 不锈钢，12 小时保温', 1, None),
        (5, '玻尿酸补水面膜 5 片', '/images/p145.jpg', 900, 150, '专柜同款小样装', 1, None),
        (6, '店铺 20 元无门槛券', '/images/p121.jpg', 600, 180, '兑换后自动发放至我的优惠券', 2, 7),
    ]

    # ---------------- 曝光 / 点击日志 ----------------
    # 4 个推荐位与前端 RecommendList.vue 的 SOURCE_MAP 一一对应：
    #   home-guess 首页猜你喜欢 / product-similar 详情相似商品 /
    #   home-history 浏览历史推荐 / home-purchase 购买过同类
    # (source, 流量权重, 点击率)
    SOURCE_PLAN = [
        ('home-guess', 0.45, 0.19),
        ('product-similar', 0.25, 0.27),
        ('home-history', 0.18, 0.23),
        ('home-purchase', 0.12, 0.31),
    ]
    source_weights = [s[1] for s in SOURCE_PLAN]
    exposure_rows = []
    exp_id = 0
    for _ in range(260):
        exp_id += 1
        uid = random.choice(consumer_ids)
        clusters = cluster_of[uid] or ['digital']
        cname = random.choice(clusters)
        pid = random.choice(sorted(online_by_cluster[cname]))
        source, _, click_rate = random.choices(SOURCE_PLAN, weights=source_weights)[0]
        clicked = 1 if random.random() < click_rate else 0
        exposure_rows.append((exp_id, uid, source, pid, clicked,
                              ago(days=random.randint(0, 13), hours=random.randint(0, 23))))

    # ---------------- 搜索历史 / 页面日志 / 操作日志 ----------------
    search_rows = []
    sh_id = 0
    for uid in consumer_ids[:24]:
        for kw in random.sample(SEARCH_KEYWORDS, random.randint(1, 3)):
            sh_id += 1
            search_rows.append((sh_id, uid, kw, ago(days=random.randint(0, 20),
                                                    hours=random.randint(0, 23))))

    page_rows = []
    pv_id = 0
    pages = ['/', '/search', '/category', '/product/100', '/product/107', '/product/145',
             '/cart', '/orders', '/user/coupons', '/user/points']
    for uid in consumer_ids:
        for _ in range(random.randint(1, 4)):
            pv_id += 1
            stay = random.randint(8, 240)
            page_rows.append((pv_id, uid, 'sess-%d-%d' % (uid, pv_id),
                              random.choice(pages), random.choice(pages),
                              ago(days=random.randint(0, 14), hours=random.randint(0, 23)),
                              stay))

    op_rows = []
    for i, (op_uid, role, op, target) in enumerate(OPERATION_LOGS, start=1):
        op_rows.append((i, op_uid, role, op, target, '127.0.0.1',
                        ago(days=random.randint(0, 14), hours=random.randint(0, 23))))

    # ---------------- 预生成推荐结果 ----------------
    interacted = {}
    for uid, pid, btype, weight, texpr in behaviors:
        interacted.setdefault(uid, set()).add(pid)

    hot_global = sorted([p[0] for p in products if p[8] == 1], key=lambda x: (-product_by_id[x][7], x))

    # 与后端 RecommendCalculateService 保持一致的常量（保证导入后首页"换一批"直接可用）
    RECOMMEND_NUM = 20        # 每用户生成池大小（对齐 RECOMMEND_NUM=20）
    PAGE_SIZE = 10            # 多样性约束按"页"生效（前端每批展示 10 条）
    MAX_CONSECUTIVE = 2       # 同二级分类连续出现上限
    MAX_CATEGORY_SHARE = 0.4  # 单页同二级分类占比上限
    T_LOW = 5                 # 行为数低于该阈值走冷启动（热门兜底）口径

    def category_of(pid):
        return product_by_id[pid][2]

    def diversify(candidates, limit):
        """类目打散重排（与后端 diversifyByCategory 同口径）。

        输入为已按分数降序排列的候选商品 id，输出为满足多样性约束的前 limit 条：
        每页（PAGE_SIZE 条）内同二级分类连续 <= MAX_CONSECUTIVE 且占比 <= MAX_CATEGORY_SHARE，
        约束无法满足时按原顺序顺延补位，保证推荐条数不缩水。
        """
        remaining = list(candidates)
        selected = []
        while len(selected) < limit and remaining:
            page_limit = min(PAGE_SIZE, limit - len(selected))
            max_per_category = max(MAX_CONSECUTIVE, int(math.ceil(MAX_CATEGORY_SHARE * page_limit)))
            page = []
            category_count = {}
            while len(page) < page_limit and remaining:
                pick = -1
                for i, pid in enumerate(remaining):
                    cat = category_of(pid)
                    if category_count.get(cat, 0) >= max_per_category:
                        continue  # 单页占比已超限
                    if len(page) >= MAX_CONSECUTIVE and all(
                            category_of(page[j]) == cat
                            for j in range(len(page) - MAX_CONSECUTIVE, len(page))):
                        continue  # 会造成同分类连续超过上限
                    pick = i
                    break
                if pick < 0:
                    pick = 0  # 当前页无法满足约束 → 按分数顺延补位
                chosen = remaining.pop(pick)
                category_count[category_of(chosen)] = category_count.get(category_of(chosen), 0) + 1
                page.append(chosen)
            selected.extend(page)
        return selected

    recommend_rows = []
    rec_id = 0
    # 商品 -> 兴趣簇（用于按"行为亲和度"补位，避免所有用户补位商品完全雷同）
    cluster_of_product = {}
    for cname, pids in online_by_cluster.items():
        for pid in pids:
            cluster_of_product[pid] = cname

    # 0) 优先使用"后端算法真实输出"的推荐池（scripts/recommend_pool.json，由 dump_recommend_pool.py 导出）：
    #    导入种子后首页"猜你喜欢"直接就是算法结果，无需先手动点"立即全量刷新推荐"；
    #    文件缺失 / 商品或用户对不上时，自动回退到下方的离线模拟逻辑。
    algo_pool = {}
    pool_file = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'recommend_pool.json')
    if os.path.exists(pool_file):
        try:
            with open(pool_file, encoding='utf-8') as f:
                raw_pool = json.load(f).get('pool', {})
            online_ids = {p[0] for p in products if p[8] == 1}
            for uid_str, items in raw_pool.items():
                uid = int(uid_str)
                valid = [it for it in items if it.get('productId') in online_ids]
                if uid in consumer_ids and len(valid) >= RECOMMEND_NUM:
                    algo_pool[uid] = valid[:RECOMMEND_NUM]
        except Exception as exc:  # 池文件损坏时不阻塞种子生成
            print('读取 recommend_pool.json 失败，回退离线模拟：%s' % exc)
            algo_pool = {}

    for uid in consumer_ids:
        seen = interacted.get(uid, set())
        clusters = cluster_of[uid]
        if uid in algo_pool:
            # 算法真实输出：商品与顺序（=类目打散重排后的展示顺序）来自后端；
            # score 沿用本种子既有口径"推荐池内名次分"（0.95 → 0.05），
            # 保证接口按 score 降序返回时即为重排后的多样性顺序（算法真实分数见刷新后的 recommend_result）
            items = algo_pool[uid]
            step = 0.9 / max(len(items) - 1, 1)
            for rank, it in enumerate(items):
                rec_id += 1
                recommend_rows.append((rec_id, uid, it['productId'], it['algorithmType'],
                                       round(max(0.95 - rank * step, 0.05), 4), 'NOW()', rank + 1))
            continue
        # 1) 个性化候选：本兴趣簇内未交互商品，按销量降序（销量相同按 id 升序，保证可复现）
        cand = []
        for cname in clusters:
            cand.extend([p for p in online_by_cluster[cname] if p not in seen])
        cand = sorted(set(cand), key=lambda x: (-product_by_id[x][7], x))
        if not cand and clusters:
            cand = [p for p in online_by_cluster['digital'] if p not in seen]
        personalized = set(cand)
        # 2) 亲和度补位：按用户历史行为在各兴趣簇的分布（跨簇浏览/收藏为弱信号）排序，
        #    优先补位"用户有过行为"的关联簇商品，最后才用全局热门兜底。
        #    E2E 实测修复：原实现直接用全局热门补位，导致不同账号 20 条池交集高达 15/20，
        #    首页"猜你喜欢"看起来千人一面；亲和度补位后各账号补位商品明显不同。
        affinity = {}
        for pid in seen:
            cname = cluster_of_product.get(pid)
            if cname:
                affinity[cname] = affinity.get(cname, 0) + 1
        related = [c for c in sorted(affinity, key=lambda c: (-affinity[c], c)) if c not in clusters]
        pad_pool = []
        for cname in related:
            pad_pool.extend(sorted([p for p in online_by_cluster[cname] if p not in seen],
                                   key=lambda x: (-product_by_id[x][7], x)))
        pad_pool.extend([p for p in hot_global if p not in seen and p not in personalized])
        for pid in pad_pool:
            if len(cand) >= RECOMMEND_NUM:
                break
            if pid not in cand:
                cand.append(pid)
        if not cand:
            continue
        cand = cand[:RECOMMEND_NUM]
        # 3) 类目打散重排
        ordered = diversify(cand, RECOMMEND_NUM)
        # 4) 分数按"重排后"名次线性递减（0.95 → 0.05），
        #    保证接口按 score 降序返回时即为打散后的展示顺序（多样性约束真正生效）
        step = 0.9 / max(len(ordered) - 1, 1)
        score_of = {pid: round(max(0.95 - i * step, 0.05), 4) for i, pid in enumerate(ordered)}
        # 5) 算法来源：行为数 >= T_LOW 的个性化结果记混合(3)，热门/亲和补位与冷启动用户记热门兜底(4)
        base_algo = 3 if len(seen) >= T_LOW else 4
        for rank, pid in enumerate(ordered):
            rec_id += 1
            algo = base_algo if pid in personalized else 4
            recommend_rows.append((rec_id, uid, pid, algo, score_of[pid], 'NOW()', rank + 1))

    # 全局热门兜底（未登录），同样预置 RECOMMEND_NUM 条支撑"换一批"
    hot_step = 0.9 / max(RECOMMEND_NUM - 1, 1)
    for rank, pid in enumerate(hot_global[:RECOMMEND_NUM]):
        rec_id += 1
        recommend_rows.append((rec_id, None, pid, 4, round(max(0.95 - rank * hot_step, 0.05), 4), 'NOW()', rank + 1))

    # ---------------- 用户积分（与流水一致） ----------------
    points_sum = {}
    for pr in points_records:
        points_sum[pr['user_id']] = points_sum.get(pr['user_id'], 0) + pr['change']
    user_rows = [(u[0], u[1], u[2], u[3], u[4], u[5], u[6], u[7],
                  max(points_sum.get(u[0], 0), 0)) for u in user_rows]

    # #21：种子对账断言（金额、物流、退款、积分、券核销）
    reconcile_problems = []
    order_by_id = {o['id']: o for o in orders}
    for o in orders:
        if abs(round(o['total'] - o['discount'] - o['pay_amount'], 2)) > 0.001:
            reconcile_problems.append('order %d total-discount != pay_amount' % o['id'])
    logistics_orders = {l['order_id'] for l in logistics}
    for o in orders:
        if o['status'] in (2, 3, 4, 6, 7) and o['id'] not in logistics_orders:
            reconcile_problems.append('order %d 已发货/已签收/退款中/已退款缺少物流记录' % o['id'])
        if o['status'] == 7:
            full_refund = [r for r in refunds if r['order_id'] == o['id'] and r['status'] == 1
                           and abs(r['amount'] - o['pay_amount']) < 0.001]
            if not full_refund:
                reconcile_problems.append('order %d 已退款但缺少审核通过的全额退款单' % o['id'])
    for r in refunds:
        if r['status'] not in (0, 1, 2):
            reconcile_problems.append('refund %d 使用废弃 status=%d' % (r['id'], r['status']))
        if r['prev_status'] not in (1, 2, 4):
            reconcile_problems.append('refund %d prev_order_status=%d 非合法履约状态' % (r['id'], r['prev_status']))
        if r['status'] == 0 and r['create'] != ago(hours=2):
            reconcile_problems.append('refund %d 待审核退款创建时间过旧，会被超时任务自动拒绝' % r['id'])
    for o in orders:
        if o['status'] == 2 and o['day_ago'] > 3:
            reconcile_problems.append('order %d 已发货超过 3 天，有被自动确认收货风险' % o['id'])
        if o['status'] == 4 and not o['complete']:
            reconcile_problems.append('order %d 已完成但缺少 complete_time' % o['id'])
    for pr in points_records:
        if pr['actual'] != pr['change']:
            reconcile_problems.append('points_record %d actual_deduct != change_amount' % pr['id'])
    used_uc_bindings = {(u[1], u[2], u[5]) for u in user_coupons if u[3] == 1}
    for uid, oid, cid, c_discount, use_expr, create_expr in used_coupon_rows:
        if (uid, cid, oid) not in used_uc_bindings:
            reconcile_problems.append('order %d 用券未绑定已核销 user_coupon' % oid)
    for u in user_rows:
        expected = max(points_sum.get(u[0], 0), 0)
        if u[8] != expected:
            reconcile_problems.append('user %d 积分余额与流水不一致' % u[0])

    # ---------------- 输出 SQL ----------------
    w('-- ============================================================')
    w('-- 完整演示种子数据（由 scripts/generate_seed_data.py 生成，random.seed(2026)）')
    w('-- 覆盖：分类补充、用户、店铺、运费、商品、SKU、地址、购物车、订单、支付、物流、')
    w('--       退款、评价、积分、优惠券、促销、积分商城、行为、评分、推荐结果、')
    w('--       曝光点击日志、搜索历史、页面日志、操作日志、系统配置、物流公司')
    w('-- 所有图片均指向 frontend/public/images 下的本地文件；所有时间均为相对时间表达式')
    w('-- 使用方式：docker compose up -d --build 初始化自动导入；或 mysql -uroot -p mall < seed-test-data.sql')
    w('-- ============================================================')
    w('')
    w('USE mall;')
    w('SET NAMES utf8mb4;')
    w('')
    w('SET FOREIGN_KEY_CHECKS = 0;')
    for t in ['page_view_log', 'search_history', 'recommend_result', 'user_score', 'user_behavior',
              'recommend_exposure_log', 'points_exchange_log', 'points_goods', 'points_record',
              'review', 'refund', 'order_item', 'logistics', 'payment', 'orders', 'cart',
              'user_coupon', 'promotion', 'coupon', 'address', 'sku', 'product',
              'freight_template', 'shop', 'operation_log', 'logistics_company', 'system_config', 'user']:
        w('TRUNCATE TABLE `%s`;' % t)
    w('SET FOREIGN_KEY_CHECKS = 1;')
    w('')

    # 分类补充
    w('-- 1. 补充二级分类（1~11 由 V1__init_schema.sql 插入）')
    w('INSERT IGNORE INTO `category` (`id`, `parent_id`, `name`, `sort`, `status`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %d, 1)' % (c[0], c[1], q(c[2]), c[3]) for c in NEW_CATEGORIES) + ';')
    w('')

    # 用户
    w('-- 2. 用户（管理员 admin / Admin@2026；演示账号统一 Mall@2026）')
    w('INSERT INTO `user` (`id`, `username`, `password`, `nickname`, `phone`, `email`, `role`, `status`, `points`) VALUES')
    w(',\n'.join('  (%d, %s, %s, %s, %s, %s, %d, %d, %d)'
                 % (u[0], q(u[1]), q(u[2]), q(u[3]), q(u[4]), q(u[5]), u[6], u[7], u[8])
                 for u in user_rows) + ';')
    w('')

    # 店铺
    w('-- 3. 店铺（5 家营业 + 1 家待审核）')
    w('INSERT INTO `shop` (`id`, `merchant_user_id`, `name`, `logo`, `description`, `level`, `status`,')
    w('  `contact_name`, `contact_phone`, `license_no`, `license_image`, `apply_reason`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %s, %s, %d, %d, %s, %s, %s, %s, %s)'
                 % (s[0], s[1], q(s[2]), q(s[3]), q(s[4]), s[5], s[6], q(s[7]), q(s[8]), q(s[9]), q(s[10]), q(s[11]))
                 for s in SHOPS) + ';')
    w('')

    # 运费模板
    w('-- 4. 运费模板')
    w('INSERT INTO `freight_template` (`shop_id`, `name`, `region_rule_json`, `free_shipping_threshold`, `default_fee`) VALUES')
    ft = []
    for s in SHOPS:
        rule = ('[{"region":"华东","fee":8},{"region":"华南","fee":10},{"region":"华北","fee":10},'
                '{"region":"华中","fee":10},{"region":"西南","fee":12},{"region":"西北","fee":15},'
                '{"region":"东北","fee":15},{"region":"港澳台","fee":30}]')
        threshold = freight_threshold[s[0]]
        default_fee = freight_default[s[0]]
        ft.append('  (%d, %s, %s, %s, %s)'
                  % (s[0], q('%s 默认运费模板' % s[2]), q(rule), money(threshold), money(default_fee)))
    w(',\n'.join(ft) + ';')
    w('')

    # 商品
    w('-- 5. 商品（100~112 为原有商品，113~155 为新增；status：1 上架 / 0 下架 / 2 待审核）')
    w('INSERT INTO `product` (`id`, `shop_id`, `category_id`, `name`, `main_image`, `images`, `detail`,')
    w('  `price`, `original_price`, `stock`, `sales`, `status`) VALUES')
    w(',\n'.join('  (%d, %d, %d, %s, %s, %s, %s, %s, %s, %d, %d, %d)'
                 % (p[0], p[1], p[2], q(p[3]), q('/images/p%d.jpg' % p[0]),
                    q('["/images/p%d.jpg"]' % p[0]), q('<p>%s</p>' % p[9]),
                    money(p[4]), money(p[5]), p[6], p[7], p[8])
                 for p in products) + ';')
    w('')

    # SKU
    w('-- 6. SKU')
    w('INSERT INTO `sku` (`id`, `product_id`, `spec_json`, `price`, `stock`, `image`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %s, %d, %s)'
                 % (s[0], s[1], q(s[2]), money(s[3]), s[4], q(s[5])) for s in sku_rows) + ';')
    w('')

    # 地址
    w('-- 7. 收货地址')
    w('INSERT INTO `address` (`id`, `user_id`, `receiver`, `phone`, `province`, `city`, `district`, `detail`, `is_default`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %s, %s, %s, %s, %s, %d)'
                 % (a[0], a[1], q(a[2]), q(a[3]), q(a[4]), q(a[5]), q(a[6]), q(a[7]), a[8])
                 for a in address_rows) + ';')
    w('')

    # 购物车
    w('-- 8. 购物车')
    w('INSERT INTO `cart` (`user_id`, `product_id`, `sku_id`, `quantity`, `selected`) VALUES')
    w(',\n'.join('  (%d, %d, %d, %d, %d)' % c for c in cart_rows) + ';')
    w('')

    # 订单
    w('-- 9. 订单（status 0~7 全覆盖；待付款订单 create_time=NOW() 避免被超时任务回收）')
    w('INSERT INTO `orders` (`id`, `order_no`, `user_id`, `shop_id`, `total_amount`, `freight_amount`,')
    w('  `discount_amount`, `promotion_discount_amount`, `coupon_discount_amount`, `points_deduct_amount`,')
    w('  `pay_amount`, `status`, `address_snapshot`, `pay_type`, `pay_time`, `remark`, `create_time`, `complete_time`) VALUES')
    w(',\n'.join('  (%d, %s, %d, %d, %s, %s, %s, %s, %s, %s, %s, %d, %s, %s, %s, %s, %s, %s)'
                 % (o['id'], q(o['order_no']), o['user_id'], o['shop_id'], money(o['total']),
                    money(o['freight']), money(o['discount']), money(o['promo']), money(o['coupon']),
                    money(o['points']), money(o['pay_amount']), o['status'], q(o['snapshot']),
                    'NULL' if o['pay_type'] is None else str(o['pay_type']),
                    'NULL' if o['pay_time'] is None else o['pay_time'], q(o['remark']), o['create'],
                    'NULL' if o['complete'] is None else o['complete'])
                 for o in orders) + ';')
    w('')

    # 订单明细
    w('-- 10. 订单明细')
    w('INSERT INTO `order_item` (`id`, `order_id`, `product_id`, `sku_id`, `spec_snapshot`, `product_name_snapshot`,')
    w('  `product_image_snapshot`, `price`, `quantity`, `is_gift`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %d, %d, %s, %s, %s, %s, %d, %d, %s)'
                 % (it['id'], it['order_id'], it['product_id'], it['sku_id'], q(it['spec']),
                    q(it['name']),
                    q(it['image']), money(it['price']), it['quantity'], it['is_gift'], it['create'])
                 for it in order_items) + ';')
    w('')

    # 支付
    w('-- 11. 支付记录')
    w('INSERT INTO `payment` (`id`, `order_id`, `pay_no`, `amount`, `pay_type`, `status`, `callback_time`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %s, %d, %d, %s, %s)'
                 % (p['id'], p['order_id'], q(p['pay_no']), money(p['amount']), p['pay_type'],
                    p['status'], p['callback'], p['create']) for p in payments) + ';')
    w('')

    # 物流
    w('-- 12. 物流信息')
    w('INSERT INTO `logistics` (`id`, `order_id`, `company`, `company_code`, `tracking_no`, `status`, `last_track_info`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %s, %s, %d, %s, %s)'
                 % (l['id'], l['order_id'], q(l['company']), q(l['code']), q(l['tracking_no']),
                    l['status'], q(l['track']), l['create']) for l in logistics) + ';')
    w('')

    # 退款
    w('-- 13. 退款申请（含待审核；审核通过统一 status=1，已退款订单状态由 orders.status=7 表达）')
    w('INSERT INTO `refund` (`id`, `order_id`, `order_item_id`, `type`, `reason`, `amount`, `status`, `handle_remark`, `prev_order_status`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %d, %s, %s, %d, %s, %d, %s)'
                 % (r['id'], r['order_id'], 'NULL', r['type'], q(r['reason']), money(r['amount']),
                    r['status'], q(r['handle']), r['prev_status'], r['create']) for r in refunds) + ';')
    w('')

    # 评价
    w('-- 14. 商品评价')
    w('INSERT INTO `review` (`id`, `order_item_id`, `user_id`, `product_id`, `rating`, `content`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %d, %d, %d, %s, %s)'
                 % (r['id'], r['order_item_id'], r['user_id'], r['product_id'], r['rating'],
                    q(r['content']), r['create']) for r in reviews) + ';')
    w('')

    # 积分
    w('-- 15. 积分流水（actual_deduct 与实际入账/扣回金额一致）')
    w('INSERT INTO `points_record` (`id`, `user_id`, `change_amount`, `actual_deduct`, `type`, `related_order_id`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %d, %d, %d, %d, %s)'
                 % (p['id'], p['user_id'], p['change'], p['actual'], p['type'], p['order_id'], p['create'])
                 for p in points_records) + ';')
    w('')

    # 优惠券
    w('-- 16. 优惠券模板（discount_rule 格式：{"threshold":x,"discount":y} 或 {"threshold":x,"rate":0.9}）')
    w('INSERT INTO `coupon` (`id`, `name`, `type`, `shop_id`, `discount_rule`, `valid_from`, `valid_to`, `stock`, `received_count`) VALUES')
    w(',\n'.join('  (%d, %s, %d, %s, %s, %s, %s, %d, %d)'
                 % (c[0], q(c[1]), c[2], 'NULL' if c[3] is None else str(c[3]), q(c[4]),
                    ago(days=5), ahead(days=30), c[5], c[6]) for c in coupons) + ';')
    w('')

    w('-- 17. 用户优惠券')
    w('INSERT INTO `user_coupon` (`id`, `user_id`, `coupon_id`, `status`, `use_time`, `related_order_id`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %d, %d, %s, %s, %s)'
                 % (u[0], u[1], u[2], u[3], 'NULL' if u[4] is None else u[4],
                    'NULL' if u[5] is None else str(u[5]), u[6])
                 for u in user_coupons) + ';')
    w('')

    # 促销
    w('-- 18. 促销活动（全部 SHOP 级并绑定营业店铺 1~5；含 1 条已下线）')
    w('INSERT INTO `promotion` (`name`, `type`, `rule_json`, `scope`, `scope_id`, `start_time`, `end_time`, `status`) VALUES')
    w(',\n'.join('  (%s, %d, %s, %s, %d, %s, %s, %d)'
                 % (q(p[0]), p[1], q(p[2]), q(p[3]), p[4], p[5], p[6], p[7]) for p in promotions) + ';')
    w('')

    # 积分商城
    w('-- 19. 积分商城商品')
    w('INSERT INTO `points_goods` (`id`, `name`, `image`, `points_cost`, `stock`, `description`, `goods_type`, `coupon_id`, `status`) VALUES')
    w(',\n'.join('  (%d, %s, %s, %d, %d, %s, %d, %s, 1)'
                 % (g[0], q(g[1]), q(g[2]), g[3], g[4], q(g[5]), g[6],
                    str(g[7]) if g[7] is not None else 'NULL') for g in points_goods) + ';')
    w('')

    # 行为
    w('-- 20. 用户行为（1 浏览 / 2 收藏 / 3 购买 / 4 评价）')
    w('INSERT INTO `user_behavior` (`user_id`, `product_id`, `behavior_type`, `behavior_weight`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %d, %s, %s)' % (b[0], b[1], b[2], money(b[3]), b[4]) for b in behaviors) + ';')
    w('')

    # 评分矩阵
    w('-- 21. 用户-商品评分矩阵')
    score_rows = []
    for uid, pids in interacted.items():
        for pid in sorted(pids):
            weight = sum(b[3] for b in behaviors if b[0] == uid and b[1] == pid)
            score_rows.append((uid, pid, min(round(weight / 2.0, 2), 5.00)))
    w('INSERT INTO `user_score` (`user_id`, `product_id`, `score`) VALUES')
    w(',\n'.join('  (%d, %d, %s)' % (s[0], s[1], money(s[2])) for s in score_rows) + ';')
    w('')

    # 推荐结果
    w('-- 22. 预生成推荐结果（每用户 20 条候选池 + 类目打散重排，支撑首页"换一批"；'
      '3 混合 / 4 热门兜底；user_id 为 NULL 表示未登录全局热门）')
    w('--     商品与顺序来自后端算法真实输出（scripts/recommend_pool.json，'
      '由 scripts/dump_recommend_pool.py 在全量刷新后导出）；')
    w('--     score 为推荐池内名次分（0.95 → 0.05），保证接口按 score 降序返回时即为重排后的多样性顺序；')
    w('--     无行为的冷启动用户（如 user_new）与未登录全局热门由本脚本离线模拟补齐')
    w('INSERT INTO `recommend_result` (`id`, `user_id`, `product_id`, `algorithm_type`, `score`, `generate_time`, `sort_order`) VALUES')
    w(',\n'.join('  (%d, %s, %d, %d, %.4f, %s, %d)'
                 % (r[0], 'NULL' if r[1] is None else str(r[1]), r[2], r[3], r[4], r[5], r[6])
                 for r in recommend_rows) + ';')
    w('')

    # 曝光日志
    w('-- 23. 推荐位曝光/点击日志（近 14 天，管理端 CTR 看板数据源）')
    w('INSERT INTO `recommend_exposure_log` (`id`, `user_id`, `source`, `product_id`, `clicked`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %d, %d, %s)' % (e[0], e[1], q(e[2]), e[3], e[4], e[5])
                 for e in exposure_rows) + ';')
    w('')

    # 搜索历史
    w('-- 24. 搜索历史')
    w('INSERT INTO `search_history` (`id`, `user_id`, `keyword`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %s)' % (s[0], s[1], q(s[2]), s[3]) for s in search_rows) + ';')
    w('')

    # 页面日志
    w('-- 25. 页面访问日志')
    w('INSERT INTO `page_view_log` (`id`, `user_id`, `session_id`, `page_path`, `referrer_page`, `enter_time`, `leave_time`, `stay_duration`) VALUES')
    w(',\n'.join('  (%d, %d, %s, %s, %s, %s, DATE_ADD(%s, INTERVAL %d SECOND), %d)'
                 % (p[0], p[1], q(p[2]), q(p[3]), q(p[4]), p[5], p[5], p[6], p[6])
                 for p in page_rows) + ';')
    w('')

    # 操作日志
    w('-- 26. 操作日志')
    w('INSERT INTO `operation_log` (`id`, `operator_id`, `operator_role`, `operation`, `target`, `ip`, `create_time`) VALUES')
    w(',\n'.join('  (%d, %d, %d, %s, %s, %s, %s)' % (o[0], o[1], o[2], q(o[3]), q(o[4]), q(o[5]), o[6])
                 for o in op_rows) + ';')
    w('')

    # 物流公司 & 系统配置
    w('-- 27. 物流公司字典')
    w('INSERT INTO `logistics_company` (`id`, `name`, `code`, `sort`, `status`) VALUES')
    w(',\n'.join('  (%d, %s, %s, %d, 1)' % (i, q(n), q(c), i) for i, (n, c) in enumerate(
        [('顺丰速运', 'SF'), ('圆通速递', 'YTO'), ('中通快递', 'ZTO'),
         ('申通快递', 'STO'), ('韵达快递', 'YD'), ('百世快递', 'HTKY')], start=1)) + ';')
    w('')
    w('-- 28. 系统配置')
    w('INSERT INTO `system_config` (`config_key`, `config_value`, `description`) VALUES')
    # #22：统一为前后端/定时任务共同使用的规范键名
    w("  ('site.name', '智慧商城', '网站名称'),")
    w("  ('order.timeout.minutes', '30', '订单超时取消时间（分钟）'),")
    w("  ('recommend.refresh.hours', '24', '推荐结果刷新周期（小时）'),")
    w("  ('logistics.timeout.seconds', '3', '物流查询超时（秒）');")
    w('')

    sql = '\n'.join(lines) + '\n'

    # ---------------- 静态完整性校验 ----------------
    problems = []
    problems.extend(reconcile_problems)
    order_ids = {o['id'] for o in orders}
    for it in order_items:
        if it['order_id'] not in order_ids:
            problems.append('order_item %d 引用不存在的 order_id' % it['id'])
        if it['product_id'] not in product_by_id:
            problems.append('order_item %d 引用不存在的 product_id' % it['id'])
    sku_product = {s[0]: s[1] for s in sku_rows}
    for it in order_items:
        if it['sku_id'] and sku_product.get(it['sku_id']) != it['product_id']:
            problems.append('order_item %d 的 sku 不属于该商品' % it['id'])
    for r in reviews:
        if r['order_item_id'] not in {i['id'] for i in order_items}:
            problems.append('review %d 引用不存在的 order_item' % r['id'])
    for b in behaviors:
        if b[0] not in consumer_ids:
            problems.append('behavior 引用不存在的 user %d' % b[0])
        if b[1] not in product_by_id:
            problems.append('behavior 引用不存在的 product %d' % b[1])
        if b[1] in reserved.get(b[0], set()):
            problems.append('user %d 触碰了保留的未交互商品 %d' % (b[0], b[1]))

    # 图片存在性
    img_refs = sorted(set(re.findall(r'/images/[A-Za-z0-9_./-]+', sql)))
    missing = [p for p in img_refs if not os.path.isfile(os.path.join(IMG_DIR, p[len('/images/'):]))]

    # 表结构 / 字段 / 列数静态校验
    schema = parse_schema(SCHEMA_SQL)
    sql_problems, insert_checked = verify_sql(sql, schema)
    problems.extend(sql_problems)
    rec_per_user = {}
    for r in recommend_rows:
        if r[1] is not None:
            rec_per_user[r[1]] = rec_per_user.get(r[1], 0) + 1
    short_users = [(uid, cnt) for uid, cnt in rec_per_user.items() if cnt < RECOMMEND_NUM]
    if short_users:
        problems.append('推荐结果不足 %d 条的用户：%s' % (RECOMMEND_NUM, short_users))

    # 第9批 P1：先完成全部静态校验，失败时不覆盖既有 SQL；成功后写临时文件再原子替换
    if problems:
        print('!! 数据完整性问题:')
        for p in problems[:20]:
            print('   - ' + p)
    else:
        print('数据完整性校验: 通过')
    print('图片引用 %d 个，缺失 %d 个 %s' % (len(img_refs), len(missing), missing if missing else ''))
    print('表结构静态校验：%d 张表 / %d 条 INSERT，字段全部来自 V1__init_schema.sql'
          % (len(schema), insert_checked))
    if missing or problems:
        print('!! 校验失败，未写入输出文件: %s / %s' % (OUT_SQL, INIT_SQL))
        sys.exit(1)

    # 双文件原子写入：先写临时文件再替换，避免半截 SQL
    for target in (OUT_SQL, INIT_SQL):
        tmp_sql = target + '.tmp'
        with open(tmp_sql, 'w', encoding='utf-8', newline='\n') as f:
            f.write(sql)
        os.replace(tmp_sql, target)

    print('== 生成完成 ==')
    for target in (OUT_SQL, INIT_SQL):
        print('输出文件: %s (%.1f KB)' % (target, os.path.getsize(target) / 1024.0))
    print('分类(新增): %d' % len(NEW_CATEGORIES))
    print('店铺: %d' % len(SHOPS))
    print('商品: %d (上架 %d / 待审核 %d / 下架 %d)'
          % (len(products), sum(1 for p in products if p[8] == 1),
             sum(1 for p in products if p[8] == 2), sum(1 for p in products if p[8] == 0)))
    print('SKU: %d' % len(sku_rows))
    print('用户: %d (消费者 %d / 商家 %d / 管理员 1)'
          % (len(user_rows), len(CONSUMERS), len(MERCHANTS)))
    print('行为: %d' % len(behaviors))
    print('订单: %d / 明细 %d / 支付 %d / 物流 %d / 退款 %d / 评价 %d / 积分流水 %d'
          % (len(orders), len(order_items), len(payments), len(logistics), len(refunds),
             len(reviews), len(points_records)))
    print('优惠券 %d / 用户券 %d / 促销 %d / 积分商品 %d'
          % (len(coupons), len(user_coupons), len(promotions), len(points_goods)))
    print('曝光日志 %d / 搜索 %d / 页面 %d / 操作 %d / 推荐结果 %d'
          % (len(exposure_rows), len(search_rows), len(page_rows), len(op_rows), len(recommend_rows)))
    print('推荐结果分布：%d 个登录用户（每用户目标 %d 条）+ 未登录全局热门 %d 条'
          % (len(rec_per_user), RECOMMEND_NUM, len(recommend_rows) - sum(rec_per_user.values())))
    demo_names = {c[0]: c[1] for c in CONSUMERS if c[4] in ('demo', 'cold', 'new')}
    print('  演示用户预置条数：' + ' / '.join(
        '%s=%d' % (name, rec_per_user.get(uid, 0)) for uid, name in sorted(demo_names.items())))


if __name__ == '__main__':
    build()
