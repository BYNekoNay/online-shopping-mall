# 基于协同过滤算法的智能推荐网络商城

一个面向消费者 / 商家 / 管理员三端的电商平台：后端基于 Spring Boot 2.7 + MyBatis-Plus + Redis + Redisson，前端基于 Vue 3 + Vite + Element Plus，推荐系统实现 UserCF + ItemCF 混合协同过滤（动态 α 权重、时间衰减、冷启动热门补位），并配套全链路行为埋点、跨店铺拆单、库存预扣减与 Docker 一键部署。

## 功能概览

- **消费者端**：首页个性化推荐（猜你喜欢 / 浏览历史 / 购买推荐）、商品搜索与排序、商品详情与相似商品推荐、购物车、跨店铺下单、支付、领券中心、积分兑换、满减/满赠/折扣促销、退款申请、收藏与浏览记录、商品评价、物流查询。
- **商家端**：店铺入驻与审核、商品/SKU 管理、订单发货与退款审核、优惠券与促销活动、运费模板、经营数据统计。
- **管理端**：用户/商家/商品/店铺审核、平台配置、分类与物流管理、平台看板、推荐结果手动刷新与推荐效果统计。

## 技术栈

| 层次 | 技术 |
| --- | --- |
| 后端 | JDK 17、Spring Boot 2.7.18、MyBatis-Plus、Spring Validation、Spring Data Redis、Redisson、JWT（HS256）；Knife4j/OpenAPI（当前可选、默认未启用） |
| 数据库 | MySQL 8.0（31 张表，含 behavior / recommend_result / 统计快照等） |
| 前端 | Vue 3、Vite、Vue Router、Pinia、Element Plus、ECharts、Axios |
| 推荐算法 | UserCF + ItemCF 混合协同过滤，动态 α 混合权重、时间衰减、按用户最大值归一化（`score / max`）、冷启动热门补位、相似商品 ItemCF 缓存 |
| 部署 | Docker / Docker Compose、Nginx（前端静态托管 + `/api` 反向代理） |

## 项目结构

```text
online-shopping-mall/
├── backend/                # Spring Boot 后端
│   └── src/main/java/com/pzhu/mall/
│       ├── common/         # 公共配置、返回体、异常、Redis 工具
│       ├── config/         # 启动校验、安全响应头、MyBatis-Plus 分页等
│       ├── security/       # JWT 拦截器、角色校验、账号状态缓存
│       └── modules/        # user / product / order / cart / marketing / shop /
│                           # logistics / behavior / recommend / statistics / admin / upload
├── frontend/               # Vue 3 前端（含多阶段 Dockerfile）
├── nginx/                  # Nginx 主配置与站点配置
├── scripts/                # 初始化 SQL、演示数据重置与本地一键启动脚本
├── docker-compose.yml      # MySQL + Redis + 后端 + Nginx（含前端构建）一键编排
├── Dockerfile              # 后端镜像构建文件
└── docs/文档.zip           # 项目文档归档
```

## 快速启动

### 方式一：Docker Compose 一键启动（推荐）

```bash
cp .env.example .env
# 编辑 .env，设置 MYSQL_ROOT_PASSWORD、REDIS_PASSWORD、JWT_SECRET（至少 32 字节随机串）
docker compose up -d --build
```

启动完成后访问 `http://localhost`（管理端 `/admin`，默认管理员 `admin / Admin@2026`）。
`nginx` 服务会通过 `frontend/Dockerfile` 自动完成前端 `npm ci + npm run build`，无需手动构建 `frontend/dist`。

> **演示数据说明（#26）**：`docker-compose.yml` 的 MySQL 初始化会在建库阶段依次导入 V1 表结构、
> 行为/推荐基础 SQL 与 `scripts/init-data.sql`。该文件由 `python scripts/generate_seed_data.py`
> 与 `backend/scripts/seed-test-data.sql` 同源同步生成，**首次 `docker compose up -d --build` 后即包含完整演示数据集**
> （管理员/商家/消费者三端账号、5 家店铺、商品/SKU、订单、行为与推荐结果），无需再手动导入种子即可登录演示。
>
> 如演示过程中数据被弄脏，可随时用兜底脚本重建干净库（请在 Git Bash / WSL 执行）：
>
> ```bash
> MYSQL_ROOT_PASSWORD=<与 .env 中一致> ./scripts/reset-demo.sh
> ```
>
> 脚本会重建 `mall` 库并重新导入 V1 与 `backend/scripts/seed-test-data.sql`。默认 `.env.example` 中的密码不是 `root123`，因此必须显式传入 `MYSQL_ROOT_PASSWORD`。

> 说明：`backend` 服务默认拉取 `${BACKEND_IMAGE:-ghcr.io/bynekonay/online-shopping-mall-backend:latest}`；如需本地从源码构建，可将 `backend` 服务配置改为：

```yaml
  backend:
    build: .
    image: mall-backend:local
```

### 方式二：本地开发

1. 启动 MySQL 8.0 与 Redis 7，依次导入 `backend/src/main/resources/sql/V1__init_schema.sql` 与 `backend/scripts/seed-test-data.sql`（完整演示数据）。如需重新生成数据与图片，执行 `python scripts/generate_seed_data.py`（会同步更新 `backend/scripts/seed-test-data.sql` 与 Docker 初始化入口 `scripts/init-data.sql`）、`python scripts/generate_images.py`。
2. 后端（默认连接 `localhost:3306/mall`，数据库密码默认 `123456`，可用环境变量 `DB_PASSWORD` 覆盖）：

```bash
cd backend
export DB_PASSWORD=123456   # Windows PowerShell: $env:DB_PASSWORD='123456'
mvn spring-boot:run -Dspring-boot.run.profiles=dev
# 生产环境请改用 prod profile，并设置环境变量 JWT_SECRET（至少 32 字节随机串）与 DB_PASSWORD
```

3. 前端（开发服务器启动后访问 `http://localhost:5173`，接口代理到 `http://localhost:8080`）：

```bash
cd frontend
npm install
npm run dev
```

### 测试与质量门禁

与 CI（`.github/workflows/ci.yml`）一致的本地自检：

```bash
# 后端：全量单测 + Checkstyle + SpotBugs（failOnError=true）
cd backend && mvn verify
# 前端：lint → 格式检查 → 单元测试 → 构建
cd frontend && npm run lint && npm run format:check && npm test && npm run build
```

后端 HTTP 全链路集成测试（`FullChainIntegrationTest`，TC01–TC10 三端闭环）需真实 MySQL+Redis：建库 `mall_test` 导入 V1 与演示种子后运行 `mvn test -Dtest=FullChainIntegrationTest -Dfullchain.enabled=true`（未传该参数时自动跳过，CI 不依赖外部基础设施）；服务级主链路由 `MainChainIntegrationTest` 覆盖。前端另有 API 契约测试（`frontend/api-tests/`，`npm run test:api`，95 项）与 Playwright E2E（`frontend/e2e/`，`npm run test:e2e`），需先启动后端与演示数据后运行。

> 安全取舍（#30 S-2）：营业执照上传图与商品图共用 `/uploads/**` 静态映射（文件名为服务端 UUID，不可枚举）；演示/毕设场景以“不可枚举 + 上传接口需登录/角色校验”控制访问，未对静态图增加逐次鉴权以免破坏前端 `<img>` 加载。生产环境建议将该目录迁移至私有对象存储并签发短时签名 URL。

## 关键口径与设计说明

- **数据看板转化漏斗（#17）**：采用三层“浏览 → 有效下单 → 有效支付”口径。浏览 = 登录用户商品详情页浏览次数（行为 `type=1`）；有效下单 = 已支付时间非空且状态属于 `1/2/4/6/7` 的订单（排除待付款 `0`、已取消 `5`）；有效支付 = 状态属于 `1/2/4/6` 的订单（排除已退款 `7`）。看板 tooltip 与接口 `funnelScope` 字段同步标注口径，保证 `浏览 ≥ 有效下单 ≥ 有效支付`。每日 02:00 预计算快照仍写入 Redis，管理端通过 `GET /api/admin/dashboard/snapshot` 展示“最近生成时间”供对账参考（实时指标仍以实时聚合为准）。
- **管理端字典入口下线（#22）**：订单/退款/售后状态等文案统一由前后端代码枚举维护，管理端不再暴露数据字典菜单、路由与 API；物流公司以 `logistics_company` 表为唯一数据源（管理端保留物流公司管理页）；后端字典 CRUD 保留为后续扩展预留。分类被禁用后，消费者分类树自动隐藏该分类及其子分类，但历史订单/商品快照仍可正常展示。
- **订单完成时间与售后时效（#30 #8）**：`orders.complete_time`（V1 已并入，存量库执行幂等迁移 `V11__order_complete_time.sql`）在用户确认收货与系统自动确认收货时写入，状态流转仍保持待发货 `1 → 已发货 2 → 已完成 4`（确认收货严格 `2 → 4`）。已完成订单仅允许在 `complete_time` 起 15 天内申请售后；历史时间缺失时按 `update_time → create_time` 回退，全部缺失则明确报错而不再跳过时效校验。
- **积分流水实际变动（#13 H1）**：`points_record.actual_deduct`（V1 已并入，存量库执行 `V12__points_record_actual_deduct.sql`）记录实际作用于用户余额的积分变动；过期清零场景 `change_amount` 仍写原记账值供对账，而 `actual_deduct = 0`，避免后续退款重复扣回。
- **金额与营销规则精度（#25）**：前端金额统一使用 `formatMoney` 输出两位小数；优惠券/促销规则中的金额与折扣比例最多两位小数；已领取优惠券的规则按 JSON 规范化（忽略键顺序、空白与数值尾零）比较，语义变更才拒绝。
- **小屏响应式（#30 M-1）**：375px 宽度下消费者顶栏隐藏次要入口，商品详情/订单/购物车/结算页单列展示，管理端与商家端侧边栏收起为抽屉菜单，页面无横向滚动。
- **富文本安全（#30 D-1）**：`dompurify` 保持 3.x（当前 3.2.4）版本用于商品描述等富文本 XSS 清洗。

## 默认测试账号

| 角色 | 用户名 | 密码 | 兴趣画像 / 说明 |
| --- | --- | --- | --- |
| 管理员 | `admin` | `Admin@2026` | 平台管理端（含待审核店铺/商品审核演示） |
| 数码商家 | `merchant_digital` | `Mall@2026` | 数码优选旗舰店（跨店铺拆单演示） |
| 服饰商家 | `merchant_fashion` | `Mall@2026` | 潮流服饰馆 |
| 美食商家 | `merchant_food` | `Mall@2026` | 舌尖美食铺 |
| 家居商家 | `merchant_home` | `Mall@2026` | 品质家居生活馆 |
| 美妆商家 | `merchant_beauty` | `Mall@2026` | 美妆护肤专营店 |
| 待审核商家 | `merchant_pending` | `Mall@2026` | 入驻申请待审核，供管理端审核演示 |
| 数码控 | `user_tech` | `Mall@2026` | 高频交互电子产品，推荐结果以数码为主 |
| 美妆控 | `user_beauty` | `Mall@2026` | 高频交互美妆个护 |
| 穿搭控 | `user_fashion` | `Mall@2026` | 高频交互服装鞋帽 |
| 跨界玩家 | `user_cross` | `Mall@2026` | 数码 + 家居双兴趣簇，验证混合推荐 |
| 冷启动用户 | `user_cold` | `Mall@2026` | 仅 2 条浏览记录，走 ItemCF + 热门补位 |
| 纯新用户 | `user_new` | `Mall@2026` | 0 条行为记录，走热门兜底 |
| 普通消费者 | `user1`~`user28`、`testuser` | `Mall@2026` | 按 5 个兴趣簇分布的普通用户 |

> 登录页提供「演示账号一键填充」快捷入口（仅填充用户名与密码，仍走正常登录校验）。
> 商家账号也可通过消费者端“商家入驻”流程申请店铺，再由管理员在后台审核通过。

## 推荐算法说明

1. **行为评分矩阵**：浏览 1.0 / 收藏 3.0 / 购买 5.0 / 好评 4.0，叠加指数时间衰减 `exp(-0.05 × days)`，按用户最大值归一化（`score / max`）。
2. **UserCF**：倒排索引累加共同商品内积，余弦相似度，Top-K 近邻加权推荐。
3. **ItemCF**：用户交互商品共现，余弦相似度，用于相似商品与混合推荐。
4. **混合策略**：按用户活跃度动态取 α（高活跃 0.6 / 中等 0.4），融合 UserCF 与 ItemCF 归一化得分；低活跃用户走 ItemCF + 热门补位。
5. **离线与在线协同**：每日 02:00 全量重算（推荐结果表 + 热门缓存 + 相似商品 Redis 缓存 + 用户缓存清理），02:30 增量重算最近 24h 活跃用户，行为写入后异步触发单用户刷新。

### 离线评估（可复现）

```bash
python scripts/evaluate_recommend.py                               # 默认评估 Top-10
python scripts/evaluate_recommend.py --top-n 20                    # 评估 Top-20
python scripts/evaluate_recommend.py --md-out docs/eval-output.md  # 结果另存为 Markdown
```

脚本零第三方依赖（仅 Python 标准库），直接解析 `backend/scripts/seed-test-data.sql`，无需 MySQL / 后端启动；
按时间留后 20%（按商品去重）划分训练 / 测试集，训练与测试商品不重叠。

| 算法 | P@10 | R@10 | F1@10 | NDCG@10 | Coverage | 长尾覆盖率 | 最大类目占比 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Popularity（纯热门基准） | 0.0147 | 0.0735 | 0.0245 | 0.0519 | 0.2745 | 0.0976 | 0.2500 |
| UserCF（纯用户协同过滤） | 0.1059 | 0.5343 | 0.1762 | 0.4211 | 0.9216 | 0.9024 | 0.2382 |
| ItemCF（纯物品协同过滤） | 0.1118 | 0.5637 | 0.1860 | 0.3991 | 1.0000 | 1.0000 | 0.2471 |
| Hybrid（UserCF+ItemCF 动态加权） | 0.1176 | 0.5931 | 0.1958 | 0.4382 | 1.0000 | 1.0000 | 0.2412 |
| **Hybrid + IIF/IUF + 多样性重排（线上采用口径，非离线最优）** | 0.1147 | 0.5784 | 0.1909 | 0.4339 | 1.0000 | 1.0000 | 0.2412 |

> 实测输出（56 个商品/上架 51、34 个评估用户、898 条行为、训练 597 条、Top-10；离线脚本与线上统一按最大值归一化 `score / max`）：改进版相对 Hybrid 基线 NDCG@10 -0.97%、F1@10 -2.50%、最大类目占比持平（0.2412），长尾推荐占比由 0.8029 提升到 0.8118；线上采用改进版以换取 Coverage / 长尾覆盖率 1.0000 与更高长尾曝光，离线 NDCG/F1 并非最高；
> 相对纯热门基准 F1@10 约 7.8 倍，Coverage 由 0.2745 提升到 1.0000、长尾覆盖率由 0.0976 提升到 1.0000。
> 完整 5 组基线 + 3 组消融实验与分群示例见 `docs/答辩演示手册.md` 第 4 节。