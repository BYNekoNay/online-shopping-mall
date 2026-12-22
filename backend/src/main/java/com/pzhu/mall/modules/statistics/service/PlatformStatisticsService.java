package com.pzhu.mall.modules.statistics.service;

import com.pzhu.mall.modules.behavior.entity.PageViewLog;
import com.pzhu.mall.modules.behavior.entity.UserBehavior;
import com.pzhu.mall.modules.behavior.mapper.PageViewLogMapper;
import com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper;
import com.pzhu.mall.modules.cart.entity.Cart;
import com.pzhu.mall.modules.cart.mapper.CartMapper;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.recommend.mapper.RecommendResultMapper;
import com.pzhu.mall.modules.recommend.service.RecommendCalculateService;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 平台级数据统计服务。
 */
@Service
public class PlatformStatisticsService {

    private static final Logger log = LoggerFactory.getLogger(PlatformStatisticsService.class);

    /** 运营趋势默认统计天数 */
    private static final int DEFAULT_TREND_DAYS = 30;

    /** 运营趋势最大可查询天数（防止一次拉全表） */
    private static final int MAX_TREND_DAYS = 90;

    /** 各推荐位 CTR 统计窗口（天） */
    private static final int SCENE_CTR_DAYS = 30;

    /** 推荐曝光/点击趋势统计窗口（天） */
    private static final int EXPOSURE_TREND_DAYS = 14;

    /** 推荐引擎策略摘要（与 RecommendCalculateService 实现保持一致，供前端状态条展示） */
    private static final String ENGINE_STRATEGY = "UserCF-IIF + ItemCF-IUF 混合协同过滤 + 类目打散重排";

    /** 已知推荐位 source → 中文名（保证空数据时前端也能拿到完整推荐位清单） */
    private static final Map<String, String> SOURCE_LABELS;

    /** 算法类型 → 中文名（1=UserCF / 2=ItemCF / 3=混合 / 4=热门兜底） */
    private static final Map<Integer, String> ALGORITHM_LABELS;

    static {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("home-guess", "首页猜你喜欢");
        sources.put("product-similar", "详情相似商品");
        sources.put("home-history", "浏览历史推荐");
        sources.put("home-purchase", "购买过同类");
        SOURCE_LABELS = Collections.unmodifiableMap(sources);

        Map<Integer, String> algorithms = new LinkedHashMap<>();
        algorithms.put(1, "UserCF 用户协同过滤");
        algorithms.put(2, "ItemCF 物品协同过滤");
        algorithms.put(3, "Hybrid 混合推荐");
        algorithms.put(4, "热门兜底");
        ALGORITHM_LABELS = Collections.unmodifiableMap(algorithms);
    }

    @Resource
    private OrderMapper orderMapper;

    @Resource
    private UserBehaviorMapper userBehaviorMapper;

    @Resource
    private PageViewLogMapper pageViewLogMapper;

    @Resource
    private RecommendResultMapper recommendResultMapper;

    @Resource
    private UserMapper userMapper;

    @Resource
    private CartMapper cartMapper;

    @Resource
    private com.pzhu.mall.modules.behavior.mapper.RecommendExposureLogMapper recommendExposureLogMapper;

    /**
     * 平台看板总览指标。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getDashboard() {
        log.info("[平台统计] 看板总览");
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime dayStart = LocalDate.now().atStartOfDay();

        // GMV（累计订单实付金额）
        BigDecimal gmv = orderMapper.selectAllTotalPayAmount();

        // 今日订单数
        // ST-02 修复：过滤待付款(0)/已取消(5)/已退款(7)订单，与 GMV 口径一致，避免"订单创建数"虚高
        long todayOrders = orderMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order>()
                        .eq(Order::getIsDeleted, 0)
                        .in(Order::getStatus, 1, 2, 4, 6)
                        .ge(Order::getCreateTime, dayStart)
        );

        // 今日新增用户
        // 审计修复（P1-14）：排除已软删用户，避免看板新增用户数虚高
        long newUserCount = userMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<User>()
                        .eq(User::getIsDeleted, 0)
                        .ge(User::getCreateTime, dayStart)
        );

        // 推荐点击率（近7天）
        // BE-02 修复：CTR 改用 recommend_exposure_log 真实曝光/点击（任务书 7.6"推荐算法效果（点击率）"）。
        // 分母=窗口内曝光记录数（含点击回标），分子=被点击的记录数（clicked=1）。
        // 原实现用"预生成推荐数"近似曝光、用"浏览+推荐结果 EXISTS"近似点击，口径失真；
        // RecommendResultMapper.countDistinctExposure/countDistinctRecommendClick 已弃用。
        LocalDateTime weekAgo = now.minusDays(7);
        long exposureCount = recommendExposureLogMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.behavior.entity.RecommendExposureLog>()
                        .ge(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getCreateTime, weekAgo)
        );
        long clickCount = recommendExposureLogMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.behavior.entity.RecommendExposureLog>()
                        .ge(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getCreateTime, weekAgo)
                        .eq(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getClicked, 1)
        );
        String recommendCtr = exposureCount > 0 ? String.format("%.2f%%", clickCount * 100.0 / exposureCount) : "0.00%";

        // 转化率（浏览商品用户中下单用户占比）
        // H-21 修复：原实现 selectList 全表加载进内存做 distinct，数据量大时 OOM；改为 SQL COUNT(DISTINCT) 聚合
        long browseUserCount = firstLong(userBehaviorMapper.selectObjs(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<UserBehavior>()
                        .select("COUNT(DISTINCT user_id)")
                        .eq("behavior_type", 1)
        ));
        long orderUserCount = firstLong(orderMapper.selectObjs(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<Order>()
                        .select("COUNT(DISTINCT user_id)")
                        .eq("is_deleted", 0)
                        // 审计修复（P2）：仅统计已支付有效订单（已支付/已发货/已收货/退款中，status=1,2,4,6），
                        // 已取消(5)/已退款(7) 不计入下单用户，避免转化率虚高
                        .in("status", 1, 2, 4, 6)
        ));
        // 审计修复（P2）：上界钳制，浏览用户仅计 type=1 行为时下单用户可能多于浏览用户（直接下单），
        // 转化率不得超过 100%
        double conversionRate = browseUserCount == 0 ? 0 :
                Math.min(1.0, (double) orderUserCount / browseUserCount);

        Map<String, Object> result = new HashMap<>();
        result.put("gmv", gmv);
        result.put("orderCount", todayOrders);
        result.put("newUserCount", newUserCount);
        result.put("conversionRate", BigDecimal.valueOf(conversionRate).setScale(4, RoundingMode.HALF_UP).doubleValue());
        result.put("recommendCtr", recommendCtr);
        return result;
    }

    /**
     * 细项统计（PV/UV/跳出率/停留时长/转化漏斗）。
     * <p>F-19：PV/UV/跳出率/停留时长均为登录用户口径（匿名访问不落库），结果以 trafficScope 明示。</p>
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getStatisticsDetail(LocalDate startDate, LocalDate endDate) {
        log.info("[平台统计] 细项统计 range={}~{}", startDate, endDate);
        LocalDateTime start = startDate.atStartOfDay();
        // 第8批 P2：统一半开区间 [start, endDate+1 00:00)
        LocalDateTime end = endDate.plusDays(1).atStartOfDay();

        // PV / UV — 使用 selectCount 统计
        // F-19 修复：统一为"登录用户口径"。匿名 page-enter 在 BehaviorService 直接返回 null 不落库，
        // page_view_log 中不存在匿名行；原 UV 的匿名 session 分支（COALESCE 拼 's:' 前缀）
        // 因此永远走不到，与注释声称的"UV 纳入匿名访客"矛盾。现删除死分支，UV 只按 user_id 去重，
        // PV/UV/跳出率/停留时长均为登录用户口径，看板标签同步标注（前端 admin/dashboard）。
        long pv = pageViewLogMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<PageViewLog>()
                        .ge(PageViewLog::getEnterTime, start)
                        .lt(PageViewLog::getEnterTime, end)
        );
        long uv = firstLong(pageViewLogMapper.selectObjs(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<PageViewLog>()
                        .select("COUNT(DISTINCT user_id)")
                        .ge("enter_time", start)
                        .lt("enter_time", end)
        ));

        // 第9批 P2：跳出率会话统计下推 SQL 子查询，仅返回两列聚合结果
        Map<String, Object> sessionStats = pageViewLogMapper.selectSessionBounceStats(start, end);
        long totalSessions = sessionStats == null || sessionStats.get("totalSessions") == null
                ? 0L : ((Number) sessionStats.get("totalSessions")).longValue();
        long bounceSessions = sessionStats == null || sessionStats.get("bounceSessions") == null
                ? 0L : ((Number) sessionStats.get("bounceSessions")).longValue();
        double bounceRate = totalSessions == 0 ? 0 : (double) bounceSessions / totalSessions;

        // 平均停留时长（秒）— H-21 修复：改为 SQL AVG 聚合（自动忽略 NULL，与原过滤语义一致）
        List<Object> avgObjs = pageViewLogMapper.selectObjs(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<PageViewLog>()
                        .select("AVG(stay_duration)")
                        .ge("enter_time", start)
                        .lt("enter_time", end)
        );
        double avgStay = (avgObjs == null || avgObjs.isEmpty() || avgObjs.get(0) == null)
                ? 0.0 : ((Number) avgObjs.get(0)).doubleValue();
        int avgStayDuration = (int) Math.round(avgStay);

        // 转化漏斗（使用聚合查询）
        // ST-04 口径声明：漏斗各层单位为"业务事件发生次数"（view=浏览行为条数、cart=加购行数、
        // order=订单数、pay=已支付订单数），各层分母不同，仅作趋势参考，不构成严格比率；
        // 如需严格转化率（用户级漏斗）需按 DISTINCT user_id 重算，属后续增强项
        long viewCount = userBehaviorMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<UserBehavior>()
                        .eq(UserBehavior::getBehaviorType, 1)
                        .ge(UserBehavior::getCreateTime, start)
                        .lt(UserBehavior::getCreateTime, end)
        );

        long orderCount = orderMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order>()
                        .eq(Order::getIsDeleted, 0)
                        .ge(Order::getCreateTime, start)
                        .lt(Order::getCreateTime, end)
        );
        long payCount = orderMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order>()
                        .eq(Order::getIsDeleted, 0)
                        // 审计修复（P1-14）：仅统计有效已支付订单（1待发货/2已发货/4已完成/6退款中），
                        // 原实现仅判 pay_time 非空，已退款(7)/已取消(5)订单也会计入漏斗"已支付"层
                        .in(Order::getStatus, 1, 2, 4, 6)
                        .ge(Order::getCreateTime, start)
                        .lt(Order::getCreateTime, end)
                        .isNotNull(Order::getPayTime)
        );

        // #17：购物车层改为统计加购行为(type=5)次数，而非购物车表创建时间（避免历史/未浏览加购行造成倒挂）
        long cartCount = userBehaviorMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<UserBehavior>()
                        .eq(UserBehavior::getBehaviorType, 5)
                        .ge(UserBehavior::getCreateTime, start)
                        .lt(UserBehavior::getCreateTime, end)
        );
        // 漏斗单调性兜底：加购次数不得超过浏览次数
        cartCount = Math.min(cartCount, viewCount);

        Map<String, Object> result = new HashMap<>();
        result.put("pv", pv);
        result.put("uv", uv);
        // F-19 修复：流量口径随接口返回，前端看板据此标注，避免口径只写在注释里与展示脱节
        result.put("trafficScope", "登录用户口径");
        result.put("bounceRate", BigDecimal.valueOf(bounceRate).setScale(2, RoundingMode.HALF_UP).doubleValue());
        result.put("avgStayDuration", avgStayDuration);
        Map<String, Object> funnel = new HashMap<>();
        funnel.put("view", viewCount);
        funnel.put("cart", cartCount);
        funnel.put("order", orderCount);
        funnel.put("pay", payCount);
        result.put("funnel", funnel);
        return result;
    }

    /**
     * H-21 修复：从 selectObjs 聚合查询结果中安全取出单个数值（空结果返回 0）。
     */
    private static long firstLong(List<Object> objs) {
        if (objs == null || objs.isEmpty() || objs.get(0) == null) {
            return 0L;
        }
        return ((Number) objs.get(0)).longValue();
    }

    // ========================================================================
    // 管理端看板深化：平台运营趋势 + 推荐算法监控（独立子接口，不改动既有看板字段）
    // ========================================================================

    /**
     * 近 N 天平台 GMV & 有效订单量趋势（按天聚合，无订单日期补 0）。
     *
     * <p>口径与看板 GMV 卡片一致：仅统计已支付订单（status IN (1,2,4,6)），
     * 排除待付款(0)、已取消(5)、已退款(7)，保证看板内部自洽。
     *
     * @param days 统计天数；为空或非法时取默认 30，上限 90
     * @return [{date: 'yyyy-MM-dd', gmv: BigDecimal, orderCount: Long}]，按日期升序
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getSalesTrend(Integer days) {
        int span = (days == null || days < 1) ? DEFAULT_TREND_DAYS : Math.min(days, MAX_TREND_DAYS);
        LocalDate end = LocalDate.now();
        LocalDate start = end.minusDays(span - 1L);

        List<Map<String, Object>> rows = orderMapper.selectDailySalesTrend(start.atStartOfDay());
        Map<String, Map<String, Object>> byDate = new HashMap<>();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                Object statDate = row == null ? null : row.get("statDate");
                if (statDate != null) {
                    byDate.put(String.valueOf(statDate), row);
                }
            }
        }

        List<Map<String, Object>> trend = new ArrayList<>(span);
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            String key = date.toString();
            Map<String, Object> row = byDate.get(key);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("date", key);
            item.put("gmv", row == null ? BigDecimal.ZERO : toBigDecimal(row.get("gmv")));
            item.put("orderCount", row == null ? 0L : toLong(row.get("orderCount")));
            trend.add(item);
        }
        log.info("[平台统计] 运营趋势 days={} 命中日期={}", span, byDate.size());
        return trend;
    }

    /**
     * 推荐效果与引擎状态监控（引擎概览 / 各推荐位 CTR / 近 14 天趋势 / 算法来源分布）。
     *
     * <p>全部为真实 SQL 聚合，无 mock 数据；空表/空窗口时各项返回 0 或空数组，
     * 已知推荐位与 4 种算法策略始终返回完整清单（计数补 0），避免前端图表缺项。
     *
     * @return {engine, sceneCtr, exposureTrend, algorithmDistribution, sceneWindowDays, trendWindowDays}
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getRecommendStats() {
        // 1) 引擎概览
        Map<String, Object> overview = recommendResultMapper.selectEngineOverview();
        Map<String, Object> engine = new LinkedHashMap<>();
        engine.put("strategy", ENGINE_STRATEGY);
        engine.put("candidatePool", RecommendCalculateService.RECOMMEND_NUM);
        engine.put("coveredUsers", toLong(overview == null ? null : overview.get("coveredUsers")));
        engine.put("totalResults", toLong(overview == null ? null : overview.get("totalResults")));
        engine.put("lastGenerateTime", overview == null ? null : overview.get("lastGenerateTime"));

        // 2) 各推荐位 CTR（近 30 天），已知 source 先占位补 0
        Map<String, long[]> sourceCounter = new LinkedHashMap<>();
        for (String source : SOURCE_LABELS.keySet()) {
            sourceCounter.put(source, new long[]{0L, 0L});
        }
        List<Map<String, Object>> sourceRows =
                recommendExposureLogMapper.selectSourceCtr(LocalDateTime.now().minusDays(SCENE_CTR_DAYS));
        if (sourceRows != null) {
            for (Map<String, Object> row : sourceRows) {
                if (row == null || row.get("source") == null) {
                    continue;
                }
                String source = String.valueOf(row.get("source"));
                long[] counter = sourceCounter.computeIfAbsent(source, key -> new long[]{0L, 0L});
                counter[0] += toLong(row.get("exposures"));
                counter[1] += toLong(row.get("clicks"));
            }
        }
        List<Map<String, Object>> sceneCtr = new ArrayList<>(sourceCounter.size());
        for (Map.Entry<String, long[]> entry : sourceCounter.entrySet()) {
            long exposures = entry.getValue()[0];
            long clicks = entry.getValue()[1];
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("source", entry.getKey());
            item.put("label", SOURCE_LABELS.getOrDefault(entry.getKey(), entry.getKey()));
            item.put("exposures", exposures);
            item.put("clicks", clicks);
            item.put("ctr", ctrPercent(clicks, exposures));
            sceneCtr.add(item);
        }

        // 3) 近 14 天曝光/点击/CTR 趋势（无曝光日期补 0）
        LocalDate end = LocalDate.now();
        LocalDate start = end.minusDays(EXPOSURE_TREND_DAYS - 1L);
        List<Map<String, Object>> trendRows =
                recommendExposureLogMapper.selectDailyExposureTrend(start.atStartOfDay());
        Map<String, Map<String, Object>> trendByDate = new HashMap<>();
        if (trendRows != null) {
            for (Map<String, Object> row : trendRows) {
                Object statDate = row == null ? null : row.get("statDate");
                if (statDate != null) {
                    trendByDate.put(String.valueOf(statDate), row);
                }
            }
        }
        List<Map<String, Object>> exposureTrend = new ArrayList<>(EXPOSURE_TREND_DAYS);
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            String key = date.toString();
            Map<String, Object> row = trendByDate.get(key);
            long exposures = row == null ? 0L : toLong(row.get("exposures"));
            long clicks = row == null ? 0L : toLong(row.get("clicks"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("date", key);
            item.put("exposures", exposures);
            item.put("clicks", clicks);
            item.put("ctr", ctrPercent(clicks, exposures));
            exposureTrend.add(item);
        }

        // 4) 算法来源分布（4 种策略全量返回，缺失补 0）
        Map<Integer, Long> algorithmCounter = new LinkedHashMap<>();
        for (Integer type : ALGORITHM_LABELS.keySet()) {
            algorithmCounter.put(type, 0L);
        }
        List<Map<String, Object>> algorithmRows = recommendResultMapper.selectAlgorithmDistribution();
        if (algorithmRows != null) {
            for (Map<String, Object> row : algorithmRows) {
                if (row == null || row.get("algorithmType") == null) {
                    continue;
                }
                int type = (int) toLong(row.get("algorithmType"));
                algorithmCounter.merge(type, toLong(row.get("resultCount")), Long::sum);
            }
        }
        long algorithmTotal = 0L;
        for (Long count : algorithmCounter.values()) {
            algorithmTotal += count;
        }
        List<Map<String, Object>> algorithmDistribution = new ArrayList<>(algorithmCounter.size());
        for (Map.Entry<Integer, Long> entry : algorithmCounter.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("algorithmType", entry.getKey());
            item.put("label", ALGORITHM_LABELS.getOrDefault(entry.getKey(), "未知策略"));
            item.put("resultCount", entry.getValue());
            item.put("ratio", algorithmTotal == 0 ? 0.0 : round2(entry.getValue() * 100.0 / algorithmTotal));
            algorithmDistribution.add(item);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("engine", engine);
        result.put("sceneCtr", sceneCtr);
        result.put("exposureTrend", exposureTrend);
        result.put("algorithmDistribution", algorithmDistribution);
        result.put("sceneWindowDays", SCENE_CTR_DAYS);
        result.put("trendWindowDays", EXPOSURE_TREND_DAYS);
        log.info("[平台统计] 推荐监控 覆盖用户={} 结果总数={} 推荐位={}",
                engine.get("coveredUsers"), engine.get("totalResults"), sceneCtr.size());
        return result;
    }

    /** 安全转 long（null / 非数字返回 0）。 */
    private static long toLong(Object value) {
        if (value == null) {
            return 0L;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** 安全转 BigDecimal（null / 非数字返回 0）。 */
    private static BigDecimal toBigDecimal(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        }
        if (value instanceof Number) {
            return BigDecimal.valueOf(((Number) value).doubleValue());
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    /** 保留两位小数。 */
    private static double round2(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** CTR 百分比（保留两位小数，曝光为 0 时返回 0）。 */
    private static double ctrPercent(long clicks, long exposures) {
        return exposures <= 0 ? 0.0 : round2(clicks * 100.0 / exposures);
    }
}
