package com.pzhu.mall.modules.recommend.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.modules.behavior.entity.UserBehavior;
import com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.recommend.entity.RecommendResult;
import com.pzhu.mall.modules.recommend.mapper.RecommendResultMapper;
import com.pzhu.mall.modules.recommend.vo.RecommendVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 推荐服务（查询层）。
 *
 * <p>查询优先级：Redis Sorted Set → recommend_result 表 → 热门兜底。
 */
@Service
public class RecommendService {

    private static final Logger log = LoggerFactory.getLogger(RecommendService.class);

    private static final String RECOMMEND_ZSET_KEY_PREFIX = RedisKeyPrefix.RECOMMEND + ":";
    private static final String SIMILAR_ZSET_KEY_PREFIX = RedisKeyPrefix.RECOMMEND + ":similar:";
    private static final String HOT_PRODUCTS_KEY = RedisKeyPrefix.RECOMMEND + ":hot:products";
    private static final int DEFAULT_RECOMMEND_NUM = 10;

    /**
     * 审计修复（P1-1）：用户推荐 ZSet 的位次分基线。
     * <p>写入时 score = SORT_BASE - sortOrder，读取端 reverseRange 即按 sortOrder 升序，
     * 完整保留类目打散结果（基线须远大于候选池条数）。</p>
     */
    private static final double SORT_BASE = 100_000d;

    @Resource
    private RecommendResultMapper recommendResultMapper;

    @Resource
    private ProductMapper productMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private RecommendCalculateService recommendCalculateService;

    @Resource
    private UserBehaviorMapper userBehaviorMapper;

    // FRONT-QA-02 修复：填充推荐商品真实评分（review 表聚合）
    @Resource
    private com.pzhu.mall.modules.product.mapper.ReviewMapper reviewMapper;

    // F-15 修复：可见性口径需校验店铺营业状态（冻结店铺商品不得出现在任何推荐出口）
    @Resource
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;

    /**
     * 猜你喜欢（优先 Redis → 数据库 → 热门兜底）。
     */
    public List<RecommendVO> guessYouLike(Long userId, Integer num) {
        int limit = num != null ? num : DEFAULT_RECOMMEND_NUM;

        // 1. 优先读 Redis Sorted Set
        if (userId != null) {
            List<RecommendVO> redisResults = readFromRedis(userId, limit);
            if (!redisResults.isEmpty()) {
                log.info("[推荐-猜你喜欢] 用户={} 命中Redis缓存，返回{}条", userId, redisResults.size());
                return fillRating(redisResults);
            }
        }

        // 2. 未登录或无缓存：读 recommend_result 表
        // 审计修复：小 num 请求不得污染 Redis 缓存——DB 未命中时统一按完整候选池
        // Math.max(limit, RECOMMEND_NUM) 拉取并回写 ZSet，对外仍按 limit 截取返回
        // （否则先调 num=5 再回首页调 num=20 只会返回 5 条，且前端"换一批"按钮消失）
        int poolSize = Math.max(limit, RecommendCalculateService.RECOMMEND_NUM);
        List<RecommendResult> dbResults;
        Page<RecommendResult> page = new Page<>(1, poolSize);
        if (userId != null) {
            recommendResultMapper.selectPage(page,
                    new LambdaQueryWrapper<RecommendResult>()
                            .eq(RecommendResult::getUserId, userId)
                            // 审计修复（P1-1）：必须按类目打散后的位次读取，
                            // 仅按 score DESC 会把打散结果还原成原始分数序
                            .orderByAsc(RecommendResult::getSortOrder)
                            .orderByDesc(RecommendResult::getScore)
            );
        } else {
            // 未登录：全局热门兜底（user_id IS NULL）
            recommendResultMapper.selectPage(page,
                    new LambdaQueryWrapper<RecommendResult>()
                            .isNull(RecommendResult::getUserId)
                            .orderByAsc(RecommendResult::getSortOrder)
                            .orderByDesc(RecommendResult::getScore)
            );
        }
        dbResults = page.getRecords();

        if (!dbResults.isEmpty()) {
            List<Long> productIds = dbResults.stream()
                    .map(RecommendResult::getProductId)
                    .collect(Collectors.toList());
            List<Product> products = productMapper.selectBatchIds(productIds);
            List<RecommendVO> vos = toRecommendVOList(products, dbResults);
            // 审计修复（P1-4）：候选池经可见性过滤后为空时不得回写 Redis（否则把脏数据写进缓存，
            // 后续请求持续命中空/脏结果），直接继续走热门兜底
            if (!vos.isEmpty()) {
                // 回写 Redis：写完整候选池（不是本次请求的 limit 条）
                if (userId != null) {
                    // 第7批 P2-16：回写前过滤掉已下架/已软删等不可见商品，避免脏数据入缓存
                    // F-15 修复：可见性含店铺营业状态（批量查店铺，避免 N+1）
                    Set<Long> activeShopIds = activeShopIdsOf(products);
                    Set<Long> visibleIds = products.stream()
                            .filter(p -> isVisible(p, activeShopIds))
                            .map(Product::getId)
                            .collect(Collectors.toSet());
                    List<RecommendResult> visibleResults = dbResults.stream()
                            .filter(r -> r != null && visibleIds.contains(r.getProductId()))
                            .collect(Collectors.toList());
                    if (!visibleResults.isEmpty()) {
                        writeToRedis(userId, visibleResults);
                    }
                }
                // 对外按 limit 截取返回（limit<=0 时返回空列表，避免 subList 越界）
                List<RecommendVO> limited = limit <= 0
                        ? List.of()
                        : (vos.size() > limit ? new ArrayList<>(vos.subList(0, limit)) : vos);
                log.info("[推荐-猜你喜欢] 用户={} 命中数据库，候选池{}条，返回{}条", userId, dbResults.size(), limited.size());
                return fillRating(limited);
            }
            log.info("[推荐-猜你喜欢] 用户={} 数据库候选池{}条经可见性过滤后为空，不回写缓存，走热门兜底",
                    userId, dbResults.size());
        }

        // 3. 数据库无结果：优先读取热门商品 Redis 缓存（cacheHotProducts 写入），未命中再查库兜底
        log.info("[推荐-猜你喜欢] 用户={} 无推荐结果，使用热门兜底", userId);
        List<RecommendVO> cachedHot = readHotFromRedis(limit);
        if (!cachedHot.isEmpty()) {
            return fillRating(cachedHot);
        }
        Page<Product> hotPage = new Page<>(1, limit);
        productMapper.selectPage(hotPage,
                new LambdaQueryWrapper<Product>()
                        .eq(Product::getStatus, 1)
                        // 审计修复：Product 无 @TableLogic，查询须显式排除软删商品
                        .eq(Product::getIsDeleted, 0)
                        .orderByDesc(Product::getSales)
        );
        // F-15 修复：热门兜底同样过滤冻结店铺商品（查询层只按商品状态取数，店铺状态在此批量过滤）
        Set<Long> hotActiveShopIds = activeShopIdsOf(hotPage.getRecords());
        List<RecommendVO> hotVos = hotPage.getRecords().stream()
                .filter(p -> isVisible(p, hotActiveShopIds))
                .map(p -> RecommendVO.from(p, 0.0, 4))
                .collect(Collectors.toList());
        return fillRating(hotVos);
    }

    /**
     * 相似商品推荐（ItemCF 余弦相似度）。
     *
     * <p>查询优先级：Redis Sorted Set → ItemCF 实时计算 → 同分类热门兜底。
     * 返回与目标商品被同一批用户喜爱的其他商品，而非目标商品自身。
     */
    public List<RecommendVO> similar(Long productId, Integer num) {
        int limit = num != null ? num : DEFAULT_RECOMMEND_NUM;
        // 第10批 P1：入口校验目标商品存在且可见（ONLINE 且未软删），下架/删除商品不再返回相似推荐
        Product current = productId != null ? productMapper.selectById(productId) : null;
        if (current == null || !isVisible(current)) {
            log.info("[推荐-相似商品] 商品={} 不存在或已下架，返回空列表", productId);
            return List.of();
        }

        // 1. 优先读 Redis 缓存
        List<RecommendVO> cached = readSimilarFromRedis(productId, limit);
        if (!cached.isEmpty()) {
            log.info("[推荐-相似商品] 商品={} 命中Redis缓存，返回{}条", productId, cached.size());
            return fillRating(cached);
        }
        // F-16 修复：负缓存标记的语义是"已确认无 ItemCF 相似结果"，不是"无任何结果"。
        // 原实现仅在同类热门兜底也为空时才写标记：只要同分类有热门商品，无相似结果的
        // 新品/长尾每次详情页请求都重跑全量 ItemCF（公开接口 CPU 放大面）。
        // 现改为：标记命中时跳过实时计算、直接走同分类热门兜底；无相似结果时无论兜底
        // 是否为空都写标记（60s 短 TTL，行为数据更新后可快速恢复）。
        if (!isSimilarEmptyMarked(productId)) {
            // 2. ItemCF 实时计算相似商品
            // 审计修复（P1-4）：按 max(limit, ITEMCF_M) 计算候选池，避免小 num 请求把缓存写成"只有几条"；
            // 先按可见性过滤再回写 Redis，最后才按 limit 截取返回
            int poolSize = Math.max(limit, RecommendCalculateService.ITEMCF_M);
            Map<Long, Double> similarScores = recommendCalculateService.computeSimilarProducts(productId, poolSize);
            if (similarScores != null && !similarScores.isEmpty()) {
                List<Long> productIds = new ArrayList<>(similarScores.keySet());
                List<Product> products = productMapper.selectBatchIds(productIds);
                // 过滤下架/软删/冻结店铺商品（F-15：统一口径 isVisible 含店铺状态），并按相似度得分构建 VO
                Set<Long> activeShopIds = activeShopIdsOf(products);
                Map<Long, Product> productMap = products.stream()
                        .filter(p -> isVisible(p, activeShopIds))
                        .collect(Collectors.toMap(Product::getId, p -> p));
                List<RecommendVO> vos = new ArrayList<>();
                Map<Long, Double> visibleScores = new java.util.LinkedHashMap<>();
                for (Map.Entry<Long, Double> e : similarScores.entrySet()) {
                    Product p = productMap.get(e.getKey());
                    if (p != null) {
                        vos.add(RecommendVO.from(p, e.getValue(), 2));
                        visibleScores.put(e.getKey(), e.getValue());
                    }
                }
                if (!vos.isEmpty()) {
                    // 只回写可见商品，避免已下架/已软删/冻结店铺商品进入缓存
                    writeSimilarToRedis(productId, visibleScores);
                    List<RecommendVO> limited = limit <= 0
                            ? List.of()
                            : (vos.size() > limit ? new ArrayList<>(vos.subList(0, limit)) : vos);
                    log.info("[推荐-相似商品] 商品={} ItemCF计算候选池{}条，返回{}条", productId, vos.size(), limited.size());
                    return fillRating(limited);
                }
            }
            // F-16 修复：无相似结果（计算为空，或相似商品全部不可见）一律写负缓存，
            // 不再等兜底为空才写——兜底非空时同样避免下次请求重跑全量计算
            markSimilarEmpty(productId);
        }

        // 3. 兜底：同分类热门商品（入口已校验 current 存在且可见，此处必然非空）
        log.info("[推荐-相似商品] 商品={} 无相似结果，使用同分类热门兜底", productId);
        Page<Product> similarHotPage = new Page<>(1, limit);
        productMapper.selectPage(similarHotPage,
                new LambdaQueryWrapper<Product>()
                        .eq(Product::getCategoryId, current.getCategoryId())
                        .ne(Product::getId, productId)
                        .eq(Product::getStatus, 1)
                        // 审计修复：显式排除软删商品
                        .eq(Product::getIsDeleted, 0)
                        .orderByDesc(Product::getSales)
        );
        // F-15 修复：同分类热门兜底同样过滤冻结店铺商品
        Set<Long> fallbackActiveShopIds = activeShopIdsOf(similarHotPage.getRecords());
        List<RecommendVO> similarHotVos = similarHotPage.getRecords().stream()
                .filter(p -> isVisible(p, fallbackActiveShopIds))
                .map(p -> RecommendVO.from(p, 0.0, 4))
                .collect(Collectors.toList());
        return fillRating(similarHotVos);
    }

    /** 安全修复：相似推荐空结果防穿透标记 key（短 TTL 60s，避免商品上架/行为更新后长时间无结果） */
    private static final String SIMILAR_EMPTY_KEY_PREFIX = RedisKeyPrefix.RECOMMEND + ":similar:empty:";

    private boolean isSimilarEmptyMarked(Long productId) {
        try {
            return Boolean.TRUE.equals(stringRedisTemplate.hasKey(SIMILAR_EMPTY_KEY_PREFIX + productId));
        } catch (Exception e) {
            return false;
        }
    }

    private void markSimilarEmpty(Long productId) {
        try {
            stringRedisTemplate.opsForValue()
                    .set(SIMILAR_EMPTY_KEY_PREFIX + productId, "1", java.time.Duration.ofSeconds(60));
        } catch (Exception e) {
            log.debug("[推荐-相似商品] 写入空结果标记失败 productId={}", productId, e);
        }
    }

    /**
     * 浏览历史推荐（A-1，任务书"浏览历史推荐"）。
     *
     * <p>基于用户最近浏览（user_behavior type=1）的商品，用 ItemCF 相似度召回"浏览过的同类商品"。
     * 与猜你喜欢（UserCF）互补；仅登录用户调用，无浏览记录返回空列表。
     * 准实时数据不做 Redis 缓存（每商品仅 TOP5 相似，计算成本低）。
     */
    public List<RecommendVO> historyBased(Long userId, Integer num) {
        return behaviorBased(userId, num, 1, "浏览历史");
    }

    /**
     * 购买推荐（D-5，任务书"购买推荐"）。
     *
     * <p>与 historyBased 完全同构，仅行为类型不同：基于用户最近购买
     * （user_behavior type=3）的商品，用 ItemCF 召回"购买过的同类商品"。</p>
     */
    public List<RecommendVO> purchaseBased(Long userId, Integer num) {
        return behaviorBased(userId, num, 3, "购买推荐");
    }

    /**
     * 行为推荐通用实现：基于指定行为类型（浏览 type=1 / 购买 type=3）的种子商品做 ItemCF 相似召回。
     */
    private List<RecommendVO> behaviorBased(Long userId, Integer num, int behaviorType, String tag) {
        int limit = num != null ? Math.min(Math.max(num, 1), 50) : DEFAULT_RECOMMEND_NUM;

        // 1. 取最近行为商品（去重，最多 10 个作为种子）
        List<UserBehavior> recent = userBehaviorMapper.selectList(
                new LambdaQueryWrapper<UserBehavior>()
                        .eq(UserBehavior::getUserId, userId)
                        .eq(UserBehavior::getBehaviorType, behaviorType)
                        .orderByDesc(UserBehavior::getCreateTime)
                        .last("LIMIT 50"));
        if (recent.isEmpty()) {
            return List.of();
        }
        Set<Long> viewedIds = recent.stream()
                .map(UserBehavior::getProductId)
                .filter(Objects::nonNull)
                .limit(10)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (viewedIds.isEmpty()) {
            return List.of();
        }

        // 2. 对每个种子商品取 ItemCF 相似，按"平均相似分"聚合排序
        // 审计修复（P1-3）：优先批量读 Redis recommend:similar:{pid} 缓存；
        // 仅对未命中的种子商品一次性调用 computeSimilarProductsBatch（单次加载行为矩阵、统一启用 IUF），
        // 避免原实现单次请求最多触发 10 次 user_behavior 全表扫描
        Map<Long, Double> scoreAgg = new HashMap<>();
        Map<Long, Integer> countAgg = new HashMap<>();
        Set<Long> cacheMiss = new LinkedHashSet<>();
        for (Long pid : viewedIds) {
            Map<Long, Double> cached = readSimilarScoresFromRedis(pid);
            if (cached.isEmpty()) {
                // F-16 修复：负缓存标记命中说明已确认无相似结果，不再重复触发批量计算
                if (!isSimilarEmptyMarked(pid)) {
                    cacheMiss.add(pid);
                }
                continue;
            }
            aggregateSimilarScores(cached, viewedIds, scoreAgg, countAgg);
        }
        if (!cacheMiss.isEmpty()) {
            // F-16 修复：按完整候选池 ITEMCF_M 计算并回写 Redis（原实现只算 Top5 且不回写，
            // 每次行为推荐都重跑批量计算）；聚合口径保持每种子 Top5（取有序结果前 5 条），
            // 回写则用完整池，避免小池污染 similar() 的缓存（审计 P1-4 同类教训）
            Map<Long, Map<Long, Double>> batch =
                    recommendCalculateService.computeSimilarProductsBatch(cacheMiss, RecommendCalculateService.ITEMCF_M);
            writeBackSimilarBatch(batch);
            for (Long pid : cacheMiss) {
                Map<Long, Double> sim = batch.getOrDefault(pid, Map.of());
                aggregateSimilarScores(topEntries(sim, 5), viewedIds, scoreAgg, countAgg);
            }
        }
        if (scoreAgg.isEmpty()) {
            return List.of();
        }
        List<Map.Entry<Long, Double>> ranked = scoreAgg.entrySet().stream()
                .sorted((a, b) -> Double.compare(
                        b.getValue() / countAgg.get(b.getKey()),
                        a.getValue() / countAgg.get(a.getKey())))
                .limit(limit)
                .collect(Collectors.toList());

        // 3. 批量加载商品并过滤下架/软删/冻结店铺（F-15：统一口径 isVisible 含店铺状态）
        List<Long> productIds = ranked.stream().map(Map.Entry::getKey).collect(Collectors.toList());
        List<Product> products = productMapper.selectBatchIds(productIds);
        Set<Long> activeShopIds = activeShopIdsOf(products);
        Map<Long, Product> productMap = products.stream()
                .filter(p -> isVisible(p, activeShopIds))
                .collect(Collectors.toMap(Product::getId, p -> p));
        List<RecommendVO> vos = new ArrayList<>();
        for (Map.Entry<Long, Double> e : ranked) {
            Product p = productMap.get(e.getKey());
            if (p != null) {
                // algoType=2（ItemCF）：与相似商品推荐同算法口径
                vos.add(RecommendVO.from(p, e.getValue() / countAgg.get(e.getKey()), 2));
            }
        }
        log.info("[推荐-{}] 用户={} 种子商品={} 返回{}条", tag, userId, viewedIds.size(), vos.size());
        return fillRating(vos);
    }

    // ==================== Redis 读写 ====================

    /**
     * 从 Redis Sorted Set 读取推荐结果。
     *
     * <p>审计修复（P1-4）：先读完整候选池（{@code 0, -1}）→ 按可见性过滤 → 最后才按 limit 截取，
     * 避免"先截断再过滤"导致返回条数不足。</p>
     */
    private List<RecommendVO> readFromRedis(Long userId, int limit) {
        String key = RECOMMEND_ZSET_KEY_PREFIX + userId;
        try {
            // R-06 修复：ZSet 顺序即推荐顺序，用 reverseRangeWithScores 读取，
            // 替代原"member 顺序 + 位置构造 score"（伪造分数且算法类型写死 3）
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                    stringRedisTemplate.opsForZSet().reverseRangeWithScores(key, 0, -1);
            if (tuples == null || tuples.isEmpty()) {
                return List.of();
            }
            List<Long> productIds = new ArrayList<>();
            Map<Long, Double> scoreMap = new HashMap<>();
            Map<Long, Integer> algoMap = new HashMap<>();
            for (org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> t : tuples) {
                if (t == null) {
                    continue;
                }
                // 审计修复（P2）：脏 member（null/空串）直接跳过，避免 split 抛 NPE 中断整次读取
                String member = t.getValue();
                if (member == null || member.isEmpty()) {
                    continue;
                }
                try {
                    // member 格式："productId:algorithmType:rawScore"
                    // （审计修复 P1-1：ZSet score 存位次分，真实推荐分编码在 member 里；
                    //   兼容旧格式 "productId:algorithmType" 与纯 productId）
                    Long pid;
                    int algoType = 3;
                    double rawScore = t.getScore() != null ? t.getScore() : 0.0;
                    String[] parts = member.split(":");
                    if (parts.length >= 3) {
                        pid = Long.parseLong(parts[0]);
                        algoType = Integer.parseInt(parts[1]);
                        rawScore = Double.parseDouble(parts[2]);
                    } else if (parts.length == 2) {
                        pid = Long.parseLong(parts[0]);
                        algoType = Integer.parseInt(parts[1]);
                    } else {
                        pid = Long.parseLong(member);
                    }
                    productIds.add(pid);
                    scoreMap.put(pid, rawScore);
                    algoMap.put(pid, algoType);
                } catch (NumberFormatException e) {
                    log.warn("[推荐-Redis] 跳过非数字 member: key={}, value={}", key, member);
                }
            }
            if (productIds.isEmpty()) {
                return List.of();
            }
            List<Product> products = productMapper.selectBatchIds(productIds);
            Map<Long, Product> productMap = products.stream().collect(Collectors.toMap(Product::getId, p -> p));
            // F-15 修复：缓存命中路径同样过滤冻结店铺商品（批量查店铺）
            Set<Long> activeShopIds = activeShopIdsOf(products);
            List<RecommendVO> vos = new ArrayList<>();
            for (Long pid : productIds) {
                Product p = productMap.get(pid);
                // 审计修复：缓存命中路径同样过滤已下架/已软删商品
                if (isVisible(p, activeShopIds)) {
                    // E2E 实测修复：algorithmType 从缓存 member 还原，避免缓存命中后推荐理由角标全部退化为"为你智能精选"
                    vos.add(RecommendVO.from(p, scoreMap.getOrDefault(pid, 0.0), algoMap.getOrDefault(pid, 3)));
                }
            }
            // 过滤完成后再按 limit 截取（先截断再过滤会因下架商品占位而返回不足 limit 条）
            return truncate(vos, limit);
        } catch (Exception e) {
            // 审计修复（P2）：Redis 异常（连接失败/类型异常）降级为缓存未命中，继续走 DB 回源
            log.warn("[推荐-缓存] 读取用户推荐缓存失败，降级查库 userId={}", userId, e);
            return List.of();
        }
    }

    /**
     * 按 limit 截取（limit<=0 返回空列表，避免 subList 越界）。
     */
    private static List<RecommendVO> truncate(List<RecommendVO> vos, int limit) {
        if (vos == null || vos.isEmpty() || limit <= 0) {
            return List.of();
        }
        return vos.size() > limit ? new ArrayList<>(vos.subList(0, limit)) : vos;
    }

    /**
     * 读 recommend:similar:{productId} 缓存为原始相似度映射（行为推荐聚合用）。
     * 未命中/Redis 异常返回空 Map（调用方据此判定为缓存未命中）。
     */
    private Map<Long, Double> readSimilarScoresFromRedis(Long productId) {
        try {
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                    stringRedisTemplate.opsForZSet().reverseRangeWithScores(SIMILAR_ZSET_KEY_PREFIX + productId, 0, -1);
            if (tuples == null || tuples.isEmpty()) {
                return Map.of();
            }
            Map<Long, Double> scores = new java.util.LinkedHashMap<>();
            for (org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> t : tuples) {
                String member = t != null ? t.getValue() : null;
                if (member == null || member.isEmpty()) {
                    continue;
                }
                try {
                    Double score = t.getScore();
                    scores.put(Long.parseLong(member), score != null ? score : 0.0);
                } catch (NumberFormatException ignored) {
                    // 跳过脏 member
                }
            }
            return scores;
        } catch (Exception e) {
            log.debug("[推荐-相似商品] 读取相似缓存失败 productId={}（回退实时批量计算）", productId, e);
            return Map.of();
        }
    }

    /**
     * F-16 修复：行为推荐批量计算结果回写 Redis 相似缓存。
     * <p>只回写可见商品（下架/软删/冻结店铺不入缓存，与 similar() 回写口径一致）；
     * 无可见相似结果的种子写负缓存标记，避免下次请求重复批量计算。
     * 候选商品一次批量加载统一判定可见性，避免逐种子查库。</p>
     */
    private void writeBackSimilarBatch(Map<Long, Map<Long, Double>> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        Set<Long> candidateIds = new LinkedHashSet<>();
        for (Map<Long, Double> sim : batch.values()) {
            if (sim != null) {
                candidateIds.addAll(sim.keySet());
            }
        }
        Set<Long> visibleIds = Set.of();
        if (!candidateIds.isEmpty()) {
            List<Product> candidates = productMapper.selectBatchIds(new ArrayList<>(candidateIds));
            Set<Long> activeShopIds = activeShopIdsOf(candidates);
            visibleIds = candidates.stream()
                    .filter(p -> isVisible(p, activeShopIds))
                    .map(Product::getId)
                    .collect(Collectors.toSet());
        }
        for (Map.Entry<Long, Map<Long, Double>> entry : batch.entrySet()) {
            Long pid = entry.getKey();
            Map<Long, Double> sim = entry.getValue();
            Map<Long, Double> visibleScores = new java.util.LinkedHashMap<>();
            if (sim != null) {
                for (Map.Entry<Long, Double> e : sim.entrySet()) {
                    if (e.getKey() != null && visibleIds.contains(e.getKey())) {
                        visibleScores.put(e.getKey(), e.getValue());
                    }
                }
            }
            if (visibleScores.isEmpty()) {
                markSimilarEmpty(pid);
            } else {
                writeSimilarToRedis(pid, visibleScores);
            }
        }
    }

    /** 取有序映射的前 N 条（保持原降序，聚合口径用）。 */
    private static Map<Long, Double> topEntries(Map<Long, Double> ordered, int n) {
        if (ordered == null || ordered.isEmpty() || ordered.size() <= n) {
            return ordered == null ? Map.of() : ordered;
        }
        Map<Long, Double> top = new java.util.LinkedHashMap<>();
        for (Map.Entry<Long, Double> e : ordered.entrySet()) {
            if (top.size() >= n) {
                break;
            }
            top.put(e.getKey(), e.getValue());
        }
        return top;
    }

    /**
     * 把单个种子商品的相似结果累加进聚合器（排除种子商品自身）。
     */
    private void aggregateSimilarScores(Map<Long, Double> sim,
                                        Set<Long> seedIds,
                                        Map<Long, Double> scoreAgg,
                                        Map<Long, Integer> countAgg) {
        if (sim == null || sim.isEmpty()) {
            return;
        }
        for (Map.Entry<Long, Double> e : sim.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (seedIds.contains(e.getKey())) {
                continue; // 排除种子商品自身
            }
            scoreAgg.merge(e.getKey(), e.getValue(), Double::sum);
            countAgg.merge(e.getKey(), 1, Integer::sum);
        }
    }

    /**
     * 从 Redis 读取热门商品缓存（cacheHotProducts 写入的 ZSet，score 为热度排名分）。
     * <p>审计修复（P1-4）：先读完整候选池再过滤非上架/已删除商品，最后按 limit 截取，保持 ZSet 倒序。</p>
     */
    private List<RecommendVO> readHotFromRedis(int limit) {
        try {
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                    stringRedisTemplate.opsForZSet().reverseRangeWithScores(HOT_PRODUCTS_KEY, 0, -1);
            if (tuples == null || tuples.isEmpty()) {
                return List.of();
            }
            List<Long> productIds = new ArrayList<>();
            Map<Long, Double> scoreMap = new HashMap<>();
            for (org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> t : tuples) {
                String member = t != null ? t.getValue() : null;
                if (member == null || member.isEmpty()) {
                    continue;
                }
                try {
                    Long pid = Long.parseLong(member);
                    productIds.add(pid);
                    Double score = t.getScore();
                    scoreMap.put(pid, score != null ? score : 0.0);
                } catch (NumberFormatException ignored) {
                    // 跳过脏 member
                }
            }
            if (productIds.isEmpty()) {
                return List.of();
            }
            List<Product> products = productMapper.selectBatchIds(productIds);
            Map<Long, Product> productMap = products.stream().collect(Collectors.toMap(Product::getId, p -> p));
            // F-15 修复：热门缓存命中路径同样过滤冻结店铺商品（批量查店铺）
            Set<Long> activeShopIds = activeShopIdsOf(products);
            List<RecommendVO> vos = new ArrayList<>();
            for (Long pid : productIds) {
                Product p = productMap.get(pid);
                if (isVisible(p, activeShopIds)) {
                    vos.add(RecommendVO.from(p, scoreMap.getOrDefault(pid, 0.0), 4));
                }
            }
            return truncate(vos, limit);
        } catch (Exception e) {
            log.warn("[推荐-热门缓存] 读取失败，降级查库", e);
            return List.of();
        }
    }

    /** 清除指定用户的推荐缓存（单用户重算后调用，使新结果立即生效） */
    public void evictUserRecommendCache(Long userId) {
        if (userId == null) {
            return;
        }
        try {
            stringRedisTemplate.delete(RECOMMEND_ZSET_KEY_PREFIX + userId);
        } catch (Exception e) {
            log.warn("[推荐-缓存] 清除用户缓存失败 userId={}", userId, e);
        }
    }

    /**
     * 将推荐结果写入 Redis Sorted Set。
     * <p>审计修复：调用方统一传入完整候选池（{@code Math.max(limit, RECOMMEND_NUM)}），
     * 避免小 num 请求把缓存写成"只有几条"，导致后续大 num 请求缺数据。</p>
     *
     * <p>审计修复（P1-1）：ZSet score 改为"位次分"（{@code SORT_BASE - sortOrder}），
     * 保证读取端 reverseRange 拿到的顺序就是类目打散后的顺序；真实推荐分编码进 member
     * （{@code productId:algorithmType:rawScore}）供读取端还原显示分。</p>
     */
    private void writeToRedis(Long userId, List<RecommendResult> results) {
        if (userId == null || results.isEmpty()) {
            return;
        }
        String key = RECOMMEND_ZSET_KEY_PREFIX + userId;
        try {
            // 第7批 P2-16：写临时键 + 批量 add + expire + 原子 rename，避免删除旧键后到写入完成前出现空窗
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples = new LinkedHashSet<>();
            for (int i = 0; i < results.size(); i++) {
                RecommendResult r = results.get(i);
                if (r == null || r.getProductId() == null || r.getScore() == null) {
                    continue;
                }
                int algoType = r.getAlgorithmType() != null ? r.getAlgorithmType() : 3;
                int order = (r.getSortOrder() != null && r.getSortOrder() > 0) ? r.getSortOrder() : (i + 1);
                // E2E 实测修复：member 追加 algorithmType，避免缓存命中时丢失推荐来源
                // 审计修复（P1-1）：member 再追加 rawScore，ZSet score 存位次分保序
                tuples.add(new org.springframework.data.redis.core.DefaultTypedTuple<>(
                        r.getProductId() + ":" + algoType + ":" + r.getScore().doubleValue(),
                        SORT_BASE - order));
            }
            if (tuples.isEmpty()) {
                return;
            }
            replaceZSetAtomically(key, tuples);
            log.info("[推荐-缓存] 用户={} 写入Redis Sorted Set {}条，过期24h", userId, tuples.size());
        } catch (Exception e) {
            // 审计修复（P2）：缓存写入失败不影响本次查询返回（下次请求重新回源 DB）
            log.warn("[推荐-缓存] 用户={} 写入Redis失败（降级为不回写缓存）", userId, e);
        }
    }

    /**
     * 从 Redis Sorted Set 读取相似商品缓存。
     * <p>审计修复（P1-4）：先读完整候选池 → 过滤可见性 → 最后按 limit 截取。</p>
     */
    private List<RecommendVO> readSimilarFromRedis(Long productId, int limit) {
        String key = SIMILAR_ZSET_KEY_PREFIX + productId;
        try {
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                    stringRedisTemplate.opsForZSet().reverseRangeWithScores(key, 0, -1);
            if (tuples == null || tuples.isEmpty()) {
                return List.of();
            }
            List<Long> productIds = new ArrayList<>();
            Map<Long, Double> scoreMap = new HashMap<>();
            for (org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> t : tuples) {
                String member = t != null ? t.getValue() : null;
                if (member == null || member.isEmpty()) {
                    continue;
                }
                try {
                    Long pid = Long.parseLong(member);
                    productIds.add(pid);
                    Double score = t.getScore();
                    scoreMap.put(pid, score != null ? score : 0.0);
                } catch (NumberFormatException e) {
                    log.warn("[推荐-Redis] 跳过非数字 member: key={}, value={}", key, member);
                }
            }
            if (productIds.isEmpty()) {
                return List.of();
            }
            List<Product> products = productMapper.selectBatchIds(productIds);
            Map<Long, Product> productMap = products.stream().collect(Collectors.toMap(Product::getId, p -> p));
            // F-15 修复：相似缓存命中路径同样过滤冻结店铺商品（批量查店铺）
            Set<Long> activeShopIds = activeShopIdsOf(products);
            List<RecommendVO> vos = new ArrayList<>();
            for (Long pid : productIds) {
                Product p = productMap.get(pid);
                // 审计修复：相似缓存命中路径同样过滤已下架/已软删商品
                if (isVisible(p, activeShopIds)) {
                    vos.add(RecommendVO.from(p, scoreMap.getOrDefault(pid, 0.0), 2));
                }
            }
            return truncate(vos, limit);
        } catch (Exception e) {
            // 审计修复（P2）：Redis 异常降级为缓存未命中，继续走 ItemCF 实时计算
            log.warn("[推荐-缓存] 读取相似商品缓存失败，降级实时计算 productId={}", productId, e);
            return List.of();
        }
    }

    /**
     * 将相似商品结果写入 Redis Sorted Set（24h 过期）。
     */
    private void writeSimilarToRedis(Long productId, Map<Long, Double> scores) {
        if (scores == null || scores.isEmpty()) {
            return;
        }
        String key = SIMILAR_ZSET_KEY_PREFIX + productId;
        try {
            // 第7批 P2-16：临时键批量写入 + 过期 + 原子 rename 覆盖
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples = new LinkedHashSet<>();
            for (Map.Entry<Long, Double> e : scores.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || !Double.isFinite(e.getValue())) {
                    continue;
                }
                tuples.add(new org.springframework.data.redis.core.DefaultTypedTuple<>(
                        String.valueOf(e.getKey()), e.getValue()));
            }
            if (tuples.isEmpty()) {
                return;
            }
            replaceZSetAtomically(key, tuples);
        } catch (Exception e) {
            // 审计修复（P2）：写缓存失败不影响本次相似推荐返回
            log.warn("[推荐-缓存] 写入相似商品缓存失败 productId={}", productId, e);
        }
    }

    /**
     * 写入热门商品 Redis 缓存。
     */
    public void cacheHotProducts() {
        Page<Product> hotPage = new Page<>(1, 50);
        productMapper.selectPage(hotPage,
                new LambdaQueryWrapper<Product>()
                        .eq(Product::getStatus, 1)
                        // 审计修复：显式排除软删商品（Product 无 @TableLogic）
                        .eq(Product::getIsDeleted, 0)
                        .orderByDesc(Product::getSales)
        );
        // F-15 修复：热门缓存写入前过滤冻结店铺商品，避免冻结店铺商品进入热门缓存被持续曝光
        Set<Long> activeShopIds = activeShopIdsOf(hotPage.getRecords());
        List<Product> hotProducts = hotPage.getRecords().stream()
                .filter(p -> isVisible(p, activeShopIds))
                .collect(Collectors.toList());
        // 第7批 P2-16：临时键批量写入 + 过期 + 原子 rename，避免读请求在刷新窗口读到空热门缓存
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples = new LinkedHashSet<>();
        for (int i = 0; i < hotProducts.size(); i++) {
            tuples.add(new org.springframework.data.redis.core.DefaultTypedTuple<>(
                    String.valueOf(hotProducts.get(i).getId()),
                    (double) (hotProducts.size() - i)));
        }
        if (!tuples.isEmpty()) {
            replaceZSetAtomically(HOT_PRODUCTS_KEY, tuples);
        } else {
            stringRedisTemplate.delete(HOT_PRODUCTS_KEY);
        }
        log.info("[推荐-缓存] 热门商品缓存写入{}条", hotProducts.size());
    }

    /**
     * 第7批 P2-16：写临时键（批量 add + 24h 过期）后原子 rename 覆盖目标键；
     * 失败时清理临时键并把异常交给调用方降级处理。
     */
    private void replaceZSetAtomically(String key,
                                       Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples) {
        String tmpKey = key + ":tmp:" + java.util.UUID.randomUUID();
        try {
            stringRedisTemplate.opsForZSet().add(tmpKey, tuples);
            stringRedisTemplate.expire(tmpKey, java.time.Duration.ofHours(24));
            stringRedisTemplate.rename(tmpKey, key);
        } catch (Exception e) {
            try {
                stringRedisTemplate.delete(tmpKey);
            } catch (Exception cleanupEx) {
                // 清理临时键失败不影响降级，仅记日志
                log.debug("[推荐] 清理 ZSet 临时键失败 tmpKey={}", tmpKey, cleanupEx);
            }
            throw e;
        }
    }

    // ==================== 工具方法 ====================

    /**
     * 商品可见性统一口径（审计修复）：已上架（status=1）且未软删（is_deleted=0）。
     * <p>Product 实体没有 {@code @TableLogic}，逻辑删除与下架都不会被 MyBatis-Plus 自动过滤，
     * 因此所有推荐出口（DB 回源、Redis 缓存命中、ItemCF、热门兜底）都必须显式按此口径过滤。</p>
     *
     * <p>F-15 修复：可见性同时要求所属店铺营业中（status=1 且未删除），与商品详情/下单口径统一。
     * 原实现只看商品状态，冻结店铺商品仍出现在推荐位、点详情才报错。批量出口走
     * {@link #isVisible(Product, Set)} + {@link #activeShopIdsOf(java.util.Collection)} 一次批量查店铺，
     * 避免逐商品查店铺的 N+1；单商品入口走本方法逐查。</p>
     */
    private boolean isVisible(Product p) {
        return isProductOnline(p) && isShopActive(p.getShopId());
    }

    /** F-15 修复：批量可见性判定（activeShopIds 为同批商品涉及的营业店铺集合）。 */
    private boolean isVisible(Product p, Set<Long> activeShopIds) {
        if (!isProductOnline(p)) {
            return false;
        }
        // shopMapper 未注入（单测手工装配）时退化为仅商品状态口径，生产环境恒注入
        if (shopMapper == null) {
            return true;
        }
        return p.getShopId() != null && activeShopIds != null && activeShopIds.contains(p.getShopId());
    }

    private static boolean isProductOnline(Product p) {
        return p != null
                && Integer.valueOf(1).equals(p.getStatus())
                && Integer.valueOf(0).equals(p.getIsDeleted());
    }

    /** F-15 修复：单店铺营业判定（店铺不存在/冻结/已删均不可见）。 */
    private boolean isShopActive(Long shopId) {
        if (shopMapper == null) {
            return true;
        }
        if (shopId == null) {
            return false;
        }
        com.pzhu.mall.modules.shop.entity.Shop shop = shopMapper.selectById(shopId);
        return shop != null
                && Integer.valueOf(1).equals(shop.getStatus())
                && !Integer.valueOf(1).equals(shop.getIsDeleted());
    }

    /** F-15 修复：批量查出同批商品中营业店铺的 ID 集合（一次 selectBatchIds，避免 N+1）。 */
    private Set<Long> activeShopIdsOf(java.util.Collection<Product> products) {
        if (shopMapper == null || products == null || products.isEmpty()) {
            return Set.of();
        }
        Set<Long> shopIds = products.stream()
                .filter(Objects::nonNull)
                .map(Product::getShopId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (shopIds.isEmpty()) {
            return Set.of();
        }
        List<com.pzhu.mall.modules.shop.entity.Shop> shops = shopMapper.selectBatchIds(shopIds);
        if (shops == null || shops.isEmpty()) {
            return Set.of();
        }
        return shops.stream()
                .filter(s -> s != null && Integer.valueOf(1).equals(s.getStatus())
                        && !Integer.valueOf(1).equals(s.getIsDeleted()))
                .map(com.pzhu.mall.modules.shop.entity.Shop::getId)
                .collect(Collectors.toSet());
    }

    /**
     * 将 Product 列表与 RecommendResult 的 score/algorithmType 映射为 RecommendVO。
     */
    private List<RecommendVO> toRecommendVOList(List<Product> products, List<RecommendResult> results) {
        // F-15 修复：DB 回源路径同样过滤冻结店铺商品（批量查店铺）
        Set<Long> activeShopIds = activeShopIdsOf(products);
        Map<Long, Product> productMap = products.stream()
                // 审计修复：已下架/已软删商品不得进入推荐位
                .filter(p -> isVisible(p, activeShopIds))
                .collect(Collectors.toMap(Product::getId, p -> p));
        // E2E 实测修复：必须按 results（已按 score 降序）输出，
        // 不能按 selectBatchIds 的返回顺序（主键序）遍历，否则推荐列表顺序错乱
        // （实测 Top-1 变成池内最低分商品），前端"换一批"分页也会拿到错序结果。
        List<RecommendVO> vos = new ArrayList<>();
        for (RecommendResult r : results) {
            Product p = productMap.get(r.getProductId());
            if (p == null) {
                continue;
            }
            double score = r.getScore() != null ? r.getScore().doubleValue() : 0.0;
            int algoType = r.getAlgorithmType() != null ? r.getAlgorithmType() : 3;
            vos.add(RecommendVO.from(p, score, algoType));
        }
        return vos;
    }

    /**
     * FRONT-QA-02 修复：批量填充推荐商品真实评分（review 表按商品聚合，无评价置 null）。
     * 返回同一 List 便于链式 return；score 仍为推荐算法分数，两者语义分离。
     */
    private List<RecommendVO> fillRating(List<RecommendVO> vos) {
        if (vos == null || vos.isEmpty()) {
            return vos;
        }
        List<Long> productIds = vos.stream()
                .map(RecommendVO::getProductId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (productIds.isEmpty()) {
            return vos;
        }
        List<java.util.Map<String, Object>> rows = reviewMapper.selectAvgRatingByProductIds(productIds);
        if (rows == null || rows.isEmpty()) {
            return vos;
        }
        Map<Long, Double> ratingMap = new HashMap<>();
        for (java.util.Map<String, Object> row : rows) {
            Object pid = row.get("productId");
            Object avg = row.get("avgRating");
            if (pid instanceof Number && avg instanceof Number) {
                ratingMap.put(((Number) pid).longValue(), ((Number) avg).doubleValue());
            }
        }
        for (RecommendVO vo : vos) {
            if (vo.getProductId() != null) {
                Double avg = ratingMap.get(vo.getProductId());
                if (avg != null) {
                    vo.setRating(java.math.BigDecimal.valueOf(avg).setScale(1, java.math.RoundingMode.HALF_UP).doubleValue());
                }
            }
        }
        return vos;
    }
}
