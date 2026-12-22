package com.pzhu.mall.modules.recommend.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pzhu.mall.modules.behavior.entity.UserBehavior;
import com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.recommend.entity.RecommendResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 推荐结果离线计算服务（UserCF + ItemCF 混合协同过滤）。
 *
 * <p>算法流程：
 * <ol>
 *   <li>从 user_behavior 加载全量行为数据，构建用户-商品评分矩阵（含时间衰减）</li>
 *   <li>分别计算 UserCF 用户相似度矩阵与 ItemCF 商品相似度矩阵（倒排索引优化）</li>
 *   <li>对每个活跃用户，按混合策略（动态 α）融合 UserCF/ItemCF 得分，取 Top-N</li>
 *   <li>冷启动用户：ItemCF 结果 + 热门兜底补位</li>
 *   <li>写入 recommend_result 表，供 RecommendService 查询</li>
 * </ol>
 *
 * @see <a href="12-核心算法设计文档.md">核心算法设计文档</a> §3~§9
 */
@Service
public class RecommendCalculateService {

    private static final Logger log = LoggerFactory.getLogger(RecommendCalculateService.class);

    /** 第10批 P1：离线全量/增量刷新与实时单用户刷新互斥，避免并发覆盖推荐结果 */
    public static final java.util.concurrent.locks.ReentrantLock REFRESH_LOCK =
            new java.util.concurrent.locks.ReentrantLock();

    /** UserCF 近邻数 K */
    private static final int USERCF_K = 20;

    /** ItemCF 相似商品数 M（审计修复 P1-4：similar() 需按 max(limit, M) 计算，避免小 num 污染缓存） */
    public static final int ITEMCF_M = 10;

    /** 活跃用户阈值（高行为数） */
    private static final int T_HIGH = 20;

    /** 活跃用户阈值（低行为数，低于此值走冷启动） */
    private static final int T_LOW = 5;

    /** 混合权重：高活跃用户的 UserCF 权重 */
    private static final double ALPHA_HIGH = 0.6;

    /** 混合权重：中等活跃用户的 UserCF 权重 */
    private static final double ALPHA_MID = 0.4;

    /** 时间衰减系数 λ（0.05 ≈ 14天衰减至50%） */
    private static final double DECAY_LAMBDA = 0.05;

    /** 热门商品权重：销量 */
    private static final double HOT_W1 = 0.7;

    /** 热门商品权重：浏览量（交互次数） */
    private static final double HOT_W2 = 0.3;

    /** 推荐结果条数（放宽到 20，支撑前端"换一批"分批轮换展示）；管理端统计接口会引用该值 */
    public static final int RECOMMEND_NUM = 20;

    /** 多样性重排：同一二级分类连续出现的最大条数 */
    private static final int MAX_CONSECUTIVE_SAME_CATEGORY = 2;

    /** 多样性重排：单页同一二级分类的占比上限 */
    private static final double MAX_CATEGORY_SHARE = 0.4;

    /** 推荐位每页条数（多样性约束以"页"为单位生效，前端"换一批"按页轮换） */
    private static final int PAGE_SIZE = 10;

    /** 算法类型：纯 ItemCF（冷启动） */
    private static final int ALGO_ITEMCF = 2;

    /** 算法类型：混合推荐（UserCF + ItemCF） */
    private static final int ALGO_HYBRID = 3;

    /** 算法类型：热门兜底 */
    private static final int ALGO_HOT = 4;

    /**
     * F-17 修复：UserCF 单商品配对的用户数上限。
     * <p>爆款商品被上万用户交互时，两两配对数按平方爆炸；超过上限时仅保留对该商品评分最高的
     * {@value} 个用户参与配对（IIF 惩罚仍按全量用户数计算），把单商品配对数钳制在约 12.5 万以内。</p>
     */
    private static final int MAX_USERS_PER_ITEM = 500;

    /**
     * F-17 修复：ItemCF 单用户配对的商品数上限。
     * <p>重度活跃用户交互上千商品时配对数同样爆炸；超过上限时仅保留该用户评分最高的
     * {@value} 个商品参与配对（IUF 惩罚仍按全量商品数计算）。</p>
     */
    private static final int MAX_ITEMS_PER_USER = 200;

    /**
     * F-17 修复：相似度矩阵每行保留的 Top-K。
     * <p>下游实际只用 UserCF Top-{@value #USERCF_K} 近邻与 ItemCF Top-{@value #ITEMCF_M} 相似商品，
     * 矩阵行保留 {@value} 已留足余量，剪枝显著降低内存与后续排序成本。</p>
     */
    private static final int SIMILARITY_TOP_K = 50;

    /** F-17 修复：离线评分矩阵内存缓存有效期（与离线全量任务的每日节奏对齐） */
    private static final long MATRIX_CACHE_TTL_MILLIS = java.time.Duration.ofHours(24).toMillis();

    /**
     * F-17 修复：最近一次全量/批量计算的评分矩阵缓存。
     * <p>单用户准实时刷新（calculateForUser）与在线相似批量计算优先复用该矩阵，
     * 只重算目标用户/目标商品涉及的相似度行，不再每次全表加载行为并重建双矩阵；
     * 缓存缺失或过期时回退全量加载并回填缓存。目标用户的新行为在复用前合并进矩阵副本。</p>
     */
    private volatile Map<Long, Map<Long, Double>> cachedRatingMatrix;

    private volatile long cachedMatrixAtMillis;

    private final Object matrixCacheLock = new Object();

    @Resource
    private UserBehaviorMapper userBehaviorMapper;

    @Resource
    private ProductMapper productMapper;

    @Resource
    private RecommendResultService recommendResultService;

    @Resource
    private org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    /**
     * 全量重算所有活跃用户的推荐结果。
     *
     * <p>注意：本方法不再标注 @Transactional，避免把"全量加载 + 内存矩阵计算"包进长事务；
     * 仅最终"清旧 + 批量写新"在 recommendResultService.replaceAll() 的短事务内完成。
     */
    public void calculateForAll() {
        long start = System.currentTimeMillis();
        log.info("[推荐-全量计算] 开始全量推荐计算...");

        // 1. 第10批 P1：主键游标分页加载全量行为数据（id > lastId，关闭 COUNT，消除深度 OFFSET 的 O(N²) 扫描）
        long maxRows = 500_000L; // R3: 50万条以上记录日志告警
        List<UserBehavior> allBehaviors = loadAllBehaviorsPaged(1000, maxRows);
        log.info("[推荐-全量计算] 加载行为数据 {} 条（游标分页加载）", allBehaviors.size());
        if (allBehaviors.size() > maxRows) {
            log.warn("[推荐-全量计算] 行为数据量 {} 超过阈值 {}，可能导致 OOM 或长时间计算", allBehaviors.size(), maxRows);
        }

        // 2. 构建评分矩阵（稀疏存储：userId -> (productId -> score)）
        Map<Long, Map<Long, Double>> ratingMatrix = buildRatingMatrix(allBehaviors);
        // F-17 修复：全量矩阵入内存缓存，供单用户刷新与在线相似计算复用
        cacheRatingMatrix(ratingMatrix);
        int activeUserCount = ratingMatrix.keySet().size();
        log.info("[推荐-全量计算] 构建评分矩阵完成，活跃用户数={}", activeUserCount);

        // 3. 加载全部商品映射（仅保留上架商品）
        List<Product> allProducts = productMapper.selectList(
                new LambdaQueryWrapper<Product>()
                        .eq(Product::getStatus, 1)
                        .eq(Product::getIsDeleted, 0)
        );
        Map<Long, Product> productMap = allProducts.stream()
                .collect(Collectors.toMap(Product::getId, p -> p));
        log.info("[推荐-全量计算] 加载上架商品 {} 个", allProducts.size());

        // 4. 计算 UserCF 用户相似度（启用 IIF 热门惩罚）
        long t1 = System.currentTimeMillis();
        Map<Long, Map<Long, Double>> userSimilarity = computeUserSimilarity(ratingMatrix, true);
        log.info("[推荐-全量计算] UserCF 相似度计算完成，耗时={}ms，有效用户对数={}",
                System.currentTimeMillis() - t1, userSimilarity.size());

        // 5. 计算 ItemCF 商品相似度（启用 IUF 活跃用户惩罚）
        t1 = System.currentTimeMillis();
        Map<Long, Map<Long, Double>> itemSimilarity = computeItemSimilarity(ratingMatrix, true);
        log.info("[推荐-全量计算] ItemCF 相似度计算完成，耗时={}ms，有效商品对数={}",
                System.currentTimeMillis() - t1, itemSimilarity.size());

        // 6. 计算热门商品排序（冷启动兜底）
        t1 = System.currentTimeMillis();
        List<Map.Entry<Long, Double>> hotRank = computeHotRank(allProducts, ratingMatrix);
        log.info("[推荐-全量计算] 热门排序计算完成，耗时={}ms，TOP3: {}",
                System.currentTimeMillis() - t1,
                hotRank.stream().limit(3).map(e -> e.getKey() + "=" + String.format("%.4f", e.getValue())).toList());

        // 7. 对每个有行为的用户生成推荐
        LocalDateTime now = LocalDateTime.now();
        List<RecommendResult> allResults = new ArrayList<>();
        int hybridCount = 0, coldStartCount = 0;

        // WMI_WRONG_MAP_ITERATOR 修复：直接遍历 entrySet，避免 keySet 循环内重复 get
        for (Map.Entry<Long, Map<Long, Double>> matrixEntry : ratingMatrix.entrySet()) {
            Long userId = matrixEntry.getKey();
            Map<Long, Double> userRatings = matrixEntry.getValue();
            int behaviorCount = userRatings.size();

            List<RecommendResult> userResults;
            // R-01 修复：ratingMatrix 仅含有行为用户，behaviorCount==0 分支为死代码，删除。
            // 匿名/纯新用户（无 user_behavior 记录）不在本循环内，查询时走 RecommendService 热门兜底。
            if (behaviorCount < T_LOW) {
                // 低活跃：ItemCF + 热门补位
                userResults = buildColdStartResults(userId, userRatings, itemSimilarity, hotRank, productMap);
                coldStartCount++;
            } else {
                // 正常用户：UserCF + ItemCF 混合
                userResults = buildHybridResults(userId, userRatings, ratingMatrix, userSimilarity, itemSimilarity, productMap);
                hybridCount++;
            }

            for (RecommendResult r : userResults) {
                r.setGenerateTime(now);
            }
            allResults.addAll(userResults);
        }

        // 8. 将离线算好的 ItemCF 相似度批量回写 Redis（recommend:similar:{productId}），
        // 使详情页"相似商品"直接命中缓存，避免在线接口未命中时同步全表扫 user_behavior
        writeSimilarCaches(itemSimilarity, productMap.keySet());

        // 8.5 审计修复（P2）：追加 user_id IS NULL 的全局热门兜底记录。
        // 未登录用户（userId=null）的"猜你喜欢"直接读 recommend_result 中 user_id IS NULL 的行，
        // 原全量重算从未写入该部分，导致未登录首页只能落到实时热门查询（且换一批无数据）。
        List<RecommendResult> globalHotResults = buildHotResults(null, hotRank, productMap, ALGO_HOT);
        if (!globalHotResults.isEmpty()) {
            for (RecommendResult r : globalHotResults) {
                r.setGenerateTime(now);
            }
            applySortOrder(globalHotResults);
            allResults.addAll(globalHotResults);
            log.info("[推荐-全量计算] 追加全局热门兜底 {} 条（user_id IS NULL）", globalHotResults.size());
        }

        // 9. 批量写入数据库（短事务：清旧数据 + batch insert）
        if (!allResults.isEmpty()) {
            recommendResultService.replaceAll(allResults);
            log.info("[推荐-全量计算] 写入新推荐结果 {} 条", allResults.size());
        }

        long totalMs = System.currentTimeMillis() - start;
        log.info("[推荐-全量计算] 完成！混合={} 冷启动={} 总耗时={}ms",
                hybridCount, coldStartCount, totalMs);
    }

    // ==================== 评分矩阵构建 ====================

    /**
     * 从行为记录构建用户-商品评分矩阵。
     *
     * <p>评分 = 权重 × 时间衰减，同一用户-商品对的多条行为累加。
     * <p>仅纳入 behavior_type ∈ {1,2,3,4} 的行为（排除系统生成的无效记录）。
     */
    private Map<Long, Map<Long, Double>> buildRatingMatrix(List<UserBehavior> behaviors) {
        Map<Long, Map<Long, Double>> matrix = new HashMap<>();

        for (UserBehavior b : behaviors) {
            if (b.getUserId() == null || b.getProductId() == null || b.getBehaviorType() == null) {
                continue;
            }

            double weight = getWeight(b.getBehaviorType());
            double decay = computeDecay(b.getCreateTime());
            double score = weight * decay;

            matrix.computeIfAbsent(b.getUserId(), k -> new HashMap<>())
                    .merge(b.getProductId(), score, Double::sum);
        }

        // 按用户最大值归一化（score / max，每个用户独立归一化，避免活跃用户分数普遍偏高）
        for (Map<Long, Double> userRatings : matrix.values()) {
            normalize(userRatings);
        }

        return matrix;
    }

    /**
     * 行为类型 → 权重映射。
     *
     * <p>与 {@code 12-核心算法设计文档.md §3.1} 一致：
     * 浏览=1.0, 收藏=3.0, 购买=5.0, 评价(好评)=4.0
     */
    private double getWeight(Integer behaviorType) {
        return switch (behaviorType) {
            case 2 -> 3.0;   // 收藏
            case 3 -> 5.0;   // 购买
            case 4 -> 4.0;   // 评价（好评）
            default -> 1.0;  // 浏览
        };
    }

    /**
     * 时间衰减函数。
     *
     * <p>decay(t) = exp(-λ × days)，λ=0.05 对应约14天衰减至50%。
     *
     * <p>审计修复（P1-4）：{@code create_time} 晚于当前时间（时钟漂移/脏数据）时
     * {@code Duration.between} 返回负值，exp(-λ×负数) 会放大成 >1 的分数并污染归一化；
     * 此处钳制 days ≥ 0，未来时间一律按"刚刚"处理。</p>
     */
    private double computeDecay(LocalDateTime createTime) {
        if (createTime == null) {
            return 1.0;
        }
        double days = Math.max(0.0, java.time.Duration.between(createTime, LocalDateTime.now()).toHours() / 24.0);
        return Math.exp(-DECAY_LAMBDA * days);
    }

    /**
     * 对单个用户的评分做最大值归一化到 (0, 1]（score / max）。
     */
    private void normalize(Map<Long, Double> ratings) {
        double max = ratings.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
        if (max > 0) {
            for (Map.Entry<Long, Double> e : ratings.entrySet()) {
                e.setValue(e.getValue() / max);
            }
        }
    }

    // ==================== UserCF ====================

    /**
     * 计算用户相似度矩阵（倒排索引优化，原始余弦口径）。
     *
     * <p>保留该重载用于兼容既有单元测试与基线对比；生产计算走
     * {@link #computeUserSimilarity(Map, boolean)} 并启用 IIF 热门惩罚。
     */
    private Map<Long, Map<Long, Double>> computeUserSimilarity(Map<Long, Map<Long, Double>> ratingMatrix) {
        return computeUserSimilarity(ratingMatrix, false);
    }

    /**
     * 计算用户相似度矩阵（倒排索引优化）。
     *
     * <p>复杂度：O(Σ|item_users_i|²)，远优于 O(m²n)。
     *
     * <p>{@code useIIF=true} 时启用 UserCF-IIF 热门惩罚：共同交互商品 i 的内积贡献乘以
     * <pre>1 / ln(1 + |N(i)|)</pre>
     * 其中 |N(i)| 为交互过商品 i 的用户数。爆款商品被越多人交互，其对用户相似度的贡献越小，
     * 避免"所有人都在买"的热门商品把不相关用户拉成高相似。
     */
    private Map<Long, Map<Long, Double>> computeUserSimilarity(Map<Long, Map<Long, Double>> ratingMatrix,
                                                                boolean useIIF) {
        // 构建"商品→交互用户列表"倒排索引
        Map<Long, List<Long>> itemUsers = new HashMap<>();
        for (Map.Entry<Long, Map<Long, Double>> entry : ratingMatrix.entrySet()) {
            Long userId = entry.getKey();
            for (Long productId : entry.getValue().keySet()) {
                itemUsers.computeIfAbsent(productId, k -> new ArrayList<>()).add(userId);
            }
        }

        // 计算每个用户评分向量的模长
        Map<Long, Double> userNorm = new HashMap<>();
        for (Map.Entry<Long, Map<Long, Double>> entry : ratingMatrix.entrySet()) {
            double norm = Math.sqrt(entry.getValue().values().stream()
                    .mapToDouble(v -> v * v).sum());
            userNorm.put(entry.getKey(), norm > 0 ? norm : 1.0);
        }

        // 仅对有共同商品的用户对累加内积（逐商品累加 r[u][item] * r[v][item]）
        Map<Long, Map<Long, Double>> coRate = new HashMap<>();
        for (Map.Entry<Long, List<Long>> itemEntry : itemUsers.entrySet()) {
            Long itemId = itemEntry.getKey();
            List<Long> allUsers = itemEntry.getValue();
            // IIF 热门惩罚：1 / ln(1 + |N(i)|)（按全量用户数，配对剪枝不改变惩罚口径）
            double iif = useIIF ? 1.0 / Math.log(1 + allUsers.size()) : 1.0;
            // F-17 修复：单商品配对上限——爆款商品用户数超限时仅保留评分最高的用户参与配对，
            // 避免配对数随用户数平方爆炸（保留强信号用户，弱信号配对贡献本就被 IIF 压低）
            List<Long> users = capUsersByRating(allUsers, ratingMatrix, itemId);
            for (int i = 0; i < users.size(); i++) {
                for (int j = i + 1; j < users.size(); j++) {
                    Long u = users.get(i);
                    Long v = users.get(j);
                    double ri = ratingMatrix.get(u).getOrDefault(itemId, 0.0);
                    double rj = ratingMatrix.get(v).getOrDefault(itemId, 0.0);
                    double productScore = ri * rj * iif;
                    if (productScore > 0) {
                        coRate.computeIfAbsent(u, k -> new HashMap<>()).merge(v, productScore, Double::sum);
                        coRate.computeIfAbsent(v, k -> new HashMap<>()).merge(u, productScore, Double::sum);
                    }
                }
            }
        }

        // 余弦相似度
        Map<Long, Map<Long, Double>> similarity = new HashMap<>();
        for (Map.Entry<Long, Map<Long, Double>> entry : coRate.entrySet()) {
            Long u = entry.getKey();
            Map<Long, Double> simMap = new HashMap<>();
            for (Map.Entry<Long, Double> e : entry.getValue().entrySet()) {
                Long v = e.getKey();
                double sim = e.getValue() / (userNorm.get(u) * userNorm.get(v));
                simMap.put(v, sim);
            }
            // F-17 修复：每行 Top-K 剪枝（下游仅用 Top-USERCF_K 近邻）
            similarity.put(u, pruneTopK(simMap, SIMILARITY_TOP_K));
        }

        return similarity;
    }

    // ==================== ItemCF ====================

    /**
     * 计算商品相似度矩阵（倒排索引优化，原始余弦口径）。
     *
     * <p>保留该重载用于兼容既有单元测试与基线对比；生产计算走
     * {@link #computeItemSimilarity(Map, boolean)} 并启用 IUF 活跃用户惩罚。
     */
    private Map<Long, Map<Long, Double>> computeItemSimilarity(Map<Long, Map<Long, Double>> ratingMatrix) {
        return computeItemSimilarity(ratingMatrix, false);
    }

    /**
     * 计算商品相似度矩阵（倒排索引优化）。
     *
     * <p>复杂度：O(Σ|H(u)|²)，H(u) 为用户 u 交互过的商品集合。
     *
     * <p>{@code useIUF=true} 时启用 ItemCF-IUF 活跃用户惩罚：用户 u 贡献的商品对内积乘以
     * <pre>1 / ln(1 + |N(u)|)</pre>
     * 其中 |N(u)| 为用户 u 交互过的商品数。刷单/重度活跃用户对商品相似度的噪声被压低。
     */
    private Map<Long, Map<Long, Double>> computeItemSimilarity(Map<Long, Map<Long, Double>> ratingMatrix,
                                                                boolean useIUF) {
        // 构建"用户→交互商品列表"倒排索引
        Map<Long, List<Long>> userItems = new HashMap<>();
        for (Map.Entry<Long, Map<Long, Double>> entry : ratingMatrix.entrySet()) {
            userItems.put(entry.getKey(), new ArrayList<>(entry.getValue().keySet()));
        }

        // 计算每个商品评分向量的模长
        Map<Long, Double> itemNorm = new HashMap<>();
        for (Map<Long, Double> userRatings : ratingMatrix.values()) {
            for (Map.Entry<Long, Double> e : userRatings.entrySet()) {
                itemNorm.merge(e.getKey(), e.getValue() * e.getValue(), Double::sum);
            }
        }
        for (Map.Entry<Long, Double> e : itemNorm.entrySet()) {
            itemNorm.put(e.getKey(), Math.sqrt(e.getValue()));
        }

        // 仅对同一用户交互过的商品对累加内积
        Map<Long, Map<Long, Double>> coRate = new HashMap<>();
        for (Map.Entry<Long, List<Long>> entry : userItems.entrySet()) {
            Map<Long, Double> userRatings = ratingMatrix.get(entry.getKey());
            if (userRatings == null || entry.getValue().size() < 2) {
                continue;
            }
            // IUF 活跃用户惩罚：1 / ln(1 + |N(u)|)（按全量商品数，配对剪枝不改变惩罚口径）
            double iuf = useIUF ? 1.0 / Math.log(1 + entry.getValue().size()) : 1.0;
            // F-17 修复：单用户配对上限——重度用户商品数超限时仅保留评分最高的商品参与配对
            List<Long> items = capItemsByRating(entry.getValue(), userRatings);
            for (int i = 0; i < items.size(); i++) {
                for (int j = i + 1; j < items.size(); j++) {
                    Long pi = items.get(i);
                    Long pj = items.get(j);
                    double ri = userRatings.getOrDefault(pi, 0.0);
                    double rj = userRatings.getOrDefault(pj, 0.0);
                    double productScore = ri * rj * iuf;
                    if (productScore > 0) {
                        coRate.computeIfAbsent(pi, k -> new HashMap<>()).merge(pj, productScore, Double::sum);
                        coRate.computeIfAbsent(pj, k -> new HashMap<>()).merge(pi, productScore, Double::sum);
                    }
                }
            }
        }

        // 余弦相似度
        Map<Long, Map<Long, Double>> similarity = new HashMap<>();
        for (Map.Entry<Long, Map<Long, Double>> entry : coRate.entrySet()) {
            Long pi = entry.getKey();
            Map<Long, Double> simMap = new HashMap<>();
            for (Map.Entry<Long, Double> e : entry.getValue().entrySet()) {
                Long pj = e.getKey();
                double normI = itemNorm.getOrDefault(pi, 1.0);
                double normJ = itemNorm.getOrDefault(pj, 1.0);
                double denom = normI * normJ;
                if (denom > 0) {
                    double sim = e.getValue() / denom;
                    simMap.put(pj, sim);
                }
            }
            // F-17 修复：每行 Top-K 剪枝（下游仅用 Top-ITEMCF_M 相似商品）
            similarity.put(pi, pruneTopK(simMap, SIMILARITY_TOP_K));
        }

        return similarity;
    }

    /**
     * F-17 修复：相似度行 Top-K 剪枝（保留相似度最高的 k 个，降序）。
     * <p>行长不超过 k 时原样返回（小矩阵口径与剪枝前完全一致）。</p>
     */
    private static Map<Long, Double> pruneTopK(Map<Long, Double> simMap, int k) {
        if (simMap == null || simMap.size() <= k) {
            return simMap;
        }
        Map<Long, Double> pruned = new LinkedHashMap<>();
        simMap.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .limit(k)
                .forEach(e -> pruned.put(e.getKey(), e.getValue()));
        return pruned;
    }

    /**
     * F-17 修复：单商品配对用户剪枝——用户数超过 {@link #MAX_USERS_PER_ITEM} 时，
     * 按对该商品的评分降序保留前 {@value #MAX_USERS_PER_ITEM} 个（强信号优先，确定性排序）。
     */
    private static List<Long> capUsersByRating(List<Long> users,
                                               Map<Long, Map<Long, Double>> ratingMatrix,
                                               Long itemId) {
        if (users == null || users.size() <= MAX_USERS_PER_ITEM) {
            return users;
        }
        List<Long> sorted = new ArrayList<>(users);
        sorted.sort((a, b) -> Double.compare(
                ratingMatrix.getOrDefault(b, Map.of()).getOrDefault(itemId, 0.0),
                ratingMatrix.getOrDefault(a, Map.of()).getOrDefault(itemId, 0.0)));
        return sorted.subList(0, MAX_USERS_PER_ITEM);
    }

    /**
     * F-17 修复：单用户配对商品剪枝——商品数超过 {@link #MAX_ITEMS_PER_USER} 时，
     * 按该用户评分降序保留前 {@value #MAX_ITEMS_PER_USER} 个。
     */
    private static List<Long> capItemsByRating(List<Long> items, Map<Long, Double> userRatings) {
        if (items == null || items.size() <= MAX_ITEMS_PER_USER) {
            return items;
        }
        List<Long> sorted = new ArrayList<>(items);
        sorted.sort((a, b) -> Double.compare(
                userRatings.getOrDefault(b, 0.0), userRatings.getOrDefault(a, 0.0)));
        return sorted.subList(0, MAX_ITEMS_PER_USER);
    }

    // ==================== F-17：离线矩阵复用（单用户/单商品行计算） ====================

    /** F-17 修复：全量/批量计算后回填评分矩阵缓存。 */
    private void cacheRatingMatrix(Map<Long, Map<Long, Double>> ratingMatrix) {
        if (ratingMatrix == null) {
            return;
        }
        synchronized (matrixCacheLock) {
            cachedRatingMatrix = ratingMatrix;
            cachedMatrixAtMillis = System.currentTimeMillis();
        }
    }

    /**
     * F-17 修复：取未过期的缓存矩阵并合并目标用户的最新评分行（浅拷贝外层 Map，
     * 内层评分 Map 构建后不再修改，可安全共享）。缓存缺失/过期返回 null，调用方回退全量加载。
     */
    private Map<Long, Map<Long, Double>> cachedMatrixWithUser(Long userId, Map<Long, Double> freshRatings) {
        synchronized (matrixCacheLock) {
            if (cachedRatingMatrix == null
                    || System.currentTimeMillis() - cachedMatrixAtMillis > MATRIX_CACHE_TTL_MILLIS) {
                return null;
            }
            Map<Long, Map<Long, Double>> merged = new HashMap<>(cachedRatingMatrix);
            merged.put(userId, freshRatings);
            cachedRatingMatrix = merged;
            return merged;
        }
    }

    /** F-17 修复：取未过期的缓存矩阵（在线相似批量计算复用），缺失/过期返回 null。 */
    private Map<Long, Map<Long, Double>> freshCachedMatrix() {
        Map<Long, Map<Long, Double>> cached = cachedRatingMatrix;
        if (cached == null || System.currentTimeMillis() - cachedMatrixAtMillis > MATRIX_CACHE_TTL_MILLIS) {
            return null;
        }
        return cached;
    }

    /**
     * F-17 修复：只计算目标用户与他人的相似度行（复用离线矩阵，口径与全量
     * {@link #computeUserSimilarity(Map, boolean)} 一致：IIF 按全量用户数、配对上限与 Top-K 剪枝相同）。
     */
    private Map<Long, Double> computeUserSimilarityRow(Map<Long, Map<Long, Double>> ratingMatrix,
                                                       Long targetUserId, boolean useIIF) {
        Map<Long, Double> targetRatings = ratingMatrix.get(targetUserId);
        if (targetRatings == null || targetRatings.isEmpty()) {
            return Map.of();
        }
        // 目标商品的交互用户倒排（仅扫目标商品，复杂度远低于全矩阵两两配对）
        Map<Long, List<Long>> itemUsers = new HashMap<>();
        for (Map.Entry<Long, Map<Long, Double>> entry : ratingMatrix.entrySet()) {
            for (Long itemId : targetRatings.keySet()) {
                if (entry.getValue().containsKey(itemId)) {
                    itemUsers.computeIfAbsent(itemId, k -> new ArrayList<>()).add(entry.getKey());
                }
            }
        }
        double targetNorm = normOf(targetRatings);
        Map<Long, Double> coRate = new HashMap<>();
        for (Map.Entry<Long, List<Long>> itemEntry : itemUsers.entrySet()) {
            Long itemId = itemEntry.getKey();
            List<Long> allUsers = itemEntry.getValue();
            double iif = useIIF ? 1.0 / Math.log(1 + allUsers.size()) : 1.0;
            List<Long> users = capUsersByRating(allUsers, ratingMatrix, itemId);
            if (!users.contains(targetUserId)) {
                continue;
            }
            double ri = targetRatings.getOrDefault(itemId, 0.0);
            for (Long v : users) {
                if (v.equals(targetUserId)) {
                    continue;
                }
                double rj = ratingMatrix.getOrDefault(v, Map.of()).getOrDefault(itemId, 0.0);
                double productScore = ri * rj * iif;
                if (productScore > 0) {
                    coRate.merge(v, productScore, Double::sum);
                }
            }
        }
        Map<Long, Double> simMap = new HashMap<>();
        for (Map.Entry<Long, Double> e : coRate.entrySet()) {
            double denom = targetNorm * normOf(ratingMatrix.getOrDefault(e.getKey(), Map.of()));
            if (denom > 0) {
                simMap.put(e.getKey(), e.getValue() / denom);
            }
        }
        return pruneTopK(simMap, SIMILARITY_TOP_K);
    }

    /**
     * F-17 修复：只计算目标商品集合的 ItemCF 相似度行（复用离线矩阵，口径与全量
     * {@link #computeItemSimilarity(Map, boolean)} 一致：商品模长按全矩阵、IUF 按全量商品数、
     * 配对上限与 Top-K 剪枝相同）。
     */
    private Map<Long, Map<Long, Double>> computeItemSimilarityRows(Map<Long, Map<Long, Double>> ratingMatrix,
                                                                   Set<Long> targetItems, boolean useIUF) {
        Map<Long, Map<Long, Double>> result = new HashMap<>();
        if (targetItems == null || targetItems.isEmpty()) {
            return result;
        }
        // 商品模长（全矩阵，与全量计算一致）
        Map<Long, Double> itemNorm = new HashMap<>();
        for (Map<Long, Double> userRatings : ratingMatrix.values()) {
            for (Map.Entry<Long, Double> e : userRatings.entrySet()) {
                itemNorm.merge(e.getKey(), e.getValue() * e.getValue(), Double::sum);
            }
        }
        itemNorm.replaceAll((k, v) -> Math.sqrt(v));

        // 目标商品 → 交互用户（仅统计配对剪枝后仍含目标商品的用户，与全量配对口径一致）
        Map<Long, List<Long>> itemUsers = new HashMap<>();
        Map<Long, List<Long>> cappedItemsByUser = new HashMap<>();
        Map<Long, Double> iufByUser = new HashMap<>();
        for (Map.Entry<Long, Map<Long, Double>> entry : ratingMatrix.entrySet()) {
            List<Long> items = new ArrayList<>(entry.getValue().keySet());
            iufByUser.put(entry.getKey(), useIUF ? 1.0 / Math.log(1 + items.size()) : 1.0);
            List<Long> capped = capItemsByRating(items, entry.getValue());
            cappedItemsByUser.put(entry.getKey(), capped);
            for (Long itemId : capped) {
                if (targetItems.contains(itemId)) {
                    itemUsers.computeIfAbsent(itemId, k -> new ArrayList<>()).add(entry.getKey());
                }
            }
        }

        for (Long targetItem : targetItems) {
            Map<Long, Double> coRate = new HashMap<>();
            for (Long userId : itemUsers.getOrDefault(targetItem, List.of())) {
                Map<Long, Double> userRatings = ratingMatrix.get(userId);
                double ri = userRatings.getOrDefault(targetItem, 0.0);
                double iuf = iufByUser.getOrDefault(userId, 1.0);
                for (Long pj : cappedItemsByUser.getOrDefault(userId, List.of())) {
                    if (pj.equals(targetItem)) {
                        continue;
                    }
                    double productScore = ri * userRatings.getOrDefault(pj, 0.0) * iuf;
                    if (productScore > 0) {
                        coRate.merge(pj, productScore, Double::sum);
                    }
                }
            }
            Map<Long, Double> simMap = new HashMap<>();
            double normI = itemNorm.getOrDefault(targetItem, 1.0);
            for (Map.Entry<Long, Double> e : coRate.entrySet()) {
                double denom = normI * itemNorm.getOrDefault(e.getKey(), 1.0);
                if (denom > 0) {
                    simMap.put(e.getKey(), e.getValue() / denom);
                }
            }
            result.put(targetItem, pruneTopK(simMap, SIMILARITY_TOP_K));
        }
        return result;
    }

    private static double normOf(Map<Long, Double> ratings) {
        double norm = Math.sqrt(ratings.values().stream().mapToDouble(v -> v * v).sum());
        return norm > 0 ? norm : 1.0;
    }

    // ==================== 热门排序 ====================

    /**
     * 计算热门商品排序（用于冷启动兜底）。
     *
     * <p>hot_score(i) = 0.7 × normalized_sales(i) + 0.3 × normalized_interactions(i)
     *
     * <p>使用 product.sales 作为销量指标（DB字段），用评分矩阵中交互用户数近似浏览量。
     * 仅对状态为上架（status=1）的商品计算。
     */
    private List<Map.Entry<Long, Double>> computeHotRank(List<Product> products,
                                                          Map<Long, Map<Long, Double>> ratingMatrix) {
        // 从评分矩阵统计每个商品的交互用户数（近似浏览量）
        Map<Long, Integer> interactionCount = new HashMap<>();
        for (Map<Long, Double> userRatings : ratingMatrix.values()) {
            for (Long pid : userRatings.keySet()) {
                interactionCount.merge(pid, 1, Integer::sum);
            }
        }

        // 计算最大销量（用于最大值归一化）
        // BX_UNBOXED 修复：Integer 拆箱显式化（避免三元装箱再强转）
        double maxSales = products.stream()
                .mapToDouble(p -> p.getSales() != null ? p.getSales().intValue() : 0)
                .max().orElse(0.0);
        double maxSalesSafe = Math.max(maxSales, 1.0);

        // 计算最大交互数（用于最大值归一化）
        double maxInteract = interactionCount.values().stream().mapToDouble(Integer::doubleValue).max().orElse(0.0);
        double maxInteractSafe = Math.max(maxInteract, 1.0);

        List<Map.Entry<Long, Double>> ranked = new ArrayList<>();
        for (Product p : products) {
            double normSales = (p.getSales() != null ? p.getSales().intValue() : 0) / maxSalesSafe;
            double normViews = interactionCount.getOrDefault(p.getId(), 0) / maxInteractSafe;
            double hotScore = HOT_W1 * normSales + HOT_W2 * normViews;
            ranked.add(new AbstractMap.SimpleEntry<>(p.getId(), hotScore));
        }
        ranked.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        return ranked;
    }

    // ==================== 推荐生成 ====================

    /**
     * 高活跃用户：UserCF + ItemCF 混合推荐。
     */
    private List<RecommendResult> buildHybridResults(Long userId,
                                                      Map<Long, Double> userRatings,
                                                      Map<Long, Map<Long, Double>> ratingMatrix,
                                                      Map<Long, Map<Long, Double>> userSimilarity,
                                                      Map<Long, Map<Long, Double>> itemSimilarity,
                                                      Map<Long, Product> productMap) {
        // 1. UserCF 推荐分
        Map<Long, Double> usercfScores = computeUserCFScore(userId, userRatings, ratingMatrix, userSimilarity);

        // 2. ItemCF 推荐分
        Map<Long, Double> itemcfScores = computeItemCFScore(userId, userRatings, itemSimilarity);

        // 3. 按最大值归一化（score / max，最低正分不归零）
        Map<Long, Double> normUserCF = normalizeScores(usercfScores);
        Map<Long, Double> normItemCF = normalizeScores(itemcfScores);

        // 4. 混合（按行为数动态调整 α）
        double alpha = userRatings.size() >= T_HIGH ? ALPHA_HIGH : ALPHA_MID;
        log.debug("[推荐-混合] 用户={} 行为数={} α={}", userId, userRatings.size(), String.format("%.1f", alpha));

        Set<Long> candidates = new HashSet<>();
        candidates.addAll(normUserCF.keySet());
        candidates.addAll(normItemCF.keySet());

        Map<Long, Double> finalScores = new HashMap<>();
        for (Long pid : candidates) {
            double usercf = normUserCF.getOrDefault(pid, 0.0);
            double itemcf = normItemCF.getOrDefault(pid, 0.0);
            double score = alpha * usercf + (1 - alpha) * itemcf;
            if (score > 0) {
                finalScores.put(pid, score);
            }
        }

        return buildResults(userId, finalScores, productMap, ALGO_HYBRID);
    }

    /**
     * 审计修复（P1-1）：按最终列表顺序写入 sort_order（1 起）。
     *
     * <p>类目打散的结果必须靠显式位次落库，否则读取端按 score DESC 排序会把打散顺序还原。</p>
     */
    private void applySortOrder(List<RecommendResult> results) {
        if (results == null) {
            return;
        }
        for (int i = 0; i < results.size(); i++) {
            results.get(i).setSortOrder(i + 1);
        }
    }

    /**
     * 安全构造推荐分：非有限值（NaN/Infinity）一律降级为 0，避免 BigDecimal 抛
     * {@code NumberFormatException} 直接打挂整批计算。
     */
    private BigDecimal safeScore(double score) {
        if (!Double.isFinite(score)) {
            return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf(score).setScale(4, RoundingMode.HALF_UP);
    }

    /**
     * UserCF 推荐分计算。
     */
    private Map<Long, Double> computeUserCFScore(Long targetUserId,
                                                  Map<Long, Double> userRatings,
                                                  Map<Long, Map<Long, Double>> ratingMatrix,
                                                  Map<Long, Map<Long, Double>> userSimilarity) {
        Map<Long, Double> scores = new HashMap<>();
        Map<Long, Double> neighbors = userSimilarity.getOrDefault(targetUserId, Collections.emptyMap());

        // 取 Top-K 近邻
        List<Map.Entry<Long, Double>> topNeighbors = neighbors.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .limit(USERCF_K)
                .toList();

        Set<Long> interacted = userRatings.keySet();
        int neighborCount = 0;

        for (Map.Entry<Long, Double> neighbor : topNeighbors) {
            Long neighborId = neighbor.getKey();
            double sim = neighbor.getValue();
            Map<Long, Double> neighborRatings = ratingMatrix.get(neighborId);
            if (neighborRatings == null) {
                continue;
            }
            neighborCount++;
            for (Map.Entry<Long, Double> e : neighborRatings.entrySet()) {
                Long pid = e.getKey();
                if (interacted.contains(pid)) {
                    continue; // 跳过已交互商品
                }
                scores.merge(pid, sim * e.getValue(), Double::sum);
            }
        }

        log.debug("[推荐-UserCF] 用户={} 有效近邻数={}", targetUserId, neighborCount);
        return scores;
    }

    /**
     * ItemCF 推荐分计算。
     */
    private Map<Long, Double> computeItemCFScore(Long userId,
                                                  Map<Long, Double> userRatings,
                                                  Map<Long, Map<Long, Double>> itemSimilarity) {
        Map<Long, Double> scores = new HashMap<>();

        for (Map.Entry<Long, Double> entry : userRatings.entrySet()) {
            Long productId = entry.getKey();
            double rating = entry.getValue();
            Map<Long, Double> similarItems = itemSimilarity.getOrDefault(productId, Collections.emptyMap());

            List<Map.Entry<Long, Double>> topSimilar = similarItems.entrySet().stream()
                    .filter(e -> e.getValue() > 0)
                    .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                    .limit(ITEMCF_M)
                    .toList();

            for (Map.Entry<Long, Double> simEntry : topSimilar) {
                Long similarId = simEntry.getKey();
                if (userRatings.containsKey(similarId)) {
                    continue; // 跳过已交互
                }
                scores.merge(similarId, simEntry.getValue() * rating, Double::sum);
            }
        }

        return scores;
    }

    /**
     * 冷启动用户：ItemCF + 热门补位。
     *
     * <p>行为数 < T_LOW 时调用，先取 ItemCF 结果，再用热门商品补足到 RECOMMEND_NUM 条。
     */
    private List<RecommendResult> buildColdStartResults(Long userId,
                                                         Map<Long, Double> userRatings,
                                                         Map<Long, Map<Long, Double>> itemSimilarity,
                                                         List<Map.Entry<Long, Double>> hotRank,
                                                         Map<Long, Product> productMap) {
        // ItemCF 部分
        Map<Long, Double> itemcfScores = computeItemCFScore(userId, userRatings, itemSimilarity);
        Map<Long, Double> normItemCF = normalizeScores(itemcfScores);

        // 第7批 P2-15：冷启动 ItemCF 结果算法类型应为 2（ItemCF），而非混合(3)
        List<RecommendResult> results = buildResults(userId, normItemCF, productMap, ALGO_ITEMCF);

        // 第7批 P2-15：直接遍历 hotRank 逐条跳过已产出与已交互商品，直到补满 RECOMMEND_NUM（20 条），
        // 避免 buildHotResults 先截断 20 条后大量与 ItemCF 重叠导致最终不足 20 条
        int initialSize = results.size();
        if (results.size() < RECOMMEND_NUM) {
            Set<Long> existingProductIds = results.stream()
                    .map(RecommendResult::getProductId)
                    .collect(Collectors.toSet());
            for (Map.Entry<Long, Double> entry : hotRank) {
                if (results.size() >= RECOMMEND_NUM) {
                    break;
                }
                Long pid = entry.getKey();
                if (pid == null || existingProductIds.contains(pid) || userRatings.containsKey(pid)) {
                    continue;
                }
                Product p = productMap.get(pid);
                if (p == null || p.getStatus() == null || p.getStatus() != 1) {
                    continue;
                }
                RecommendResult r = new RecommendResult();
                r.setUserId(userId);
                r.setProductId(pid);
                r.setAlgorithmType(ALGO_HOT);
                r.setScore(safeScore(entry.getValue()));
                results.add(r);
                existingProductIds.add(pid);
            }
        }
        int fillCount = Math.max(0, results.size() - initialSize);
        log.debug("[推荐-冷启动] 用户={} ItemCF={}条 + 热门补位={}条 总计={}条",
                userId, initialSize, fillCount, results.size());

        // 热门补位会追加在 ItemCF 结果之后，必须整体重排 sort_order 才能保住最终展示顺序
        applySortOrder(results);
        return results;
    }

    /**
     * 纯热门兜底（新用户无任何行为，或全局热门缓存）。
     *
     * <p>userId=null 时写入全局热门（user_id IS NULL），供未登录用户使用。
     */
    private List<RecommendResult> buildHotResults(Long userId,
                                                   List<Map.Entry<Long, Double>> hotRank,
                                                   Map<Long, Product> productMap,
                                                   int algorithmType) {
        List<RecommendResult> results = new ArrayList<>();
        int count = 0;
        for (Map.Entry<Long, Double> entry : hotRank) {
            if (count >= RECOMMEND_NUM) {
                break;
            }
            Product p = productMap.get(entry.getKey());
            if (p == null || p.getStatus() != 1) {
                continue;
            }
            RecommendResult r = new RecommendResult();
            r.setUserId(userId);
            r.setProductId(p.getId());
            r.setAlgorithmType(algorithmType);
            r.setScore(safeScore(entry.getValue()));
            results.add(r);
            count++;
        }
        return results;
    }

    // ==================== 工具方法 ====================

    /**
     * 将全量 ItemCF 相似度结果按商品写入 Redis ZSet（Top-ITEMCF_M，仅上架商品，24h TTL）。
     * Redis 不可用时仅告警，不影响主流程。
     */
    private void writeSimilarCaches(Map<Long, Map<Long, Double>> itemSimilarity, Set<Long> onlineProductIds) {
        if (stringRedisTemplate == null || onlineProductIds == null || onlineProductIds.isEmpty()) {
            return;
        }
        Map<Long, Map<Long, Double>> similarity = itemSimilarity == null ? Map.of() : itemSimilarity;
        int written = 0;
        int markedEmpty = 0;
        int failed = 0;
        String prefix = com.pzhu.mall.common.config.RedisKeyPrefix.RECOMMEND + ":similar:";
        // F-16 修复：无相似结果的商品写空标记（与 RecommendService 在线负缓存同键），
        // 原实现直接跳过，在线请求仍会为这些商品反复触发全量 ItemCF 实时计算
        String emptyPrefix = com.pzhu.mall.common.config.RedisKeyPrefix.RECOMMEND + ":similar:empty:";
        for (Long pid : onlineProductIds) {
            // F-16 修复：单商品写失败只记录并继续整批（原实现抛异常中断整批，
            // 一个商品的 Redis 抖动会让其余全部商品失去离线缓存）
            try {
                Map<Long, Double> sims = similarity.get(pid);
                List<Map.Entry<Long, Double>> top = sims == null ? List.of() : sims.entrySet().stream()
                        .filter(e -> e.getValue() != null && e.getValue() > 0 && onlineProductIds.contains(e.getKey()))
                        .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                        .limit(ITEMCF_M)
                        .toList();
                String key = prefix + pid;
                if (top.isEmpty()) {
                    // 清掉上一轮的陈旧相似缓存并写空标记（24h 与相似缓存 TTL 对齐，次日全量重算刷新）
                    stringRedisTemplate.delete(key);
                    stringRedisTemplate.opsForValue()
                            .set(emptyPrefix + pid, "1", java.time.Duration.ofHours(24));
                    markedEmpty++;
                    continue;
                }
                // 第8批 P1：临时键批量写入 + TTL + 原子 rename 覆盖，避免 delete→add 空窗与无 TTL 陈旧键
                String tmpKey = key + ":tmp:" + java.util.UUID.randomUUID();
                try {
                    java.util.Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                            new java.util.LinkedHashSet<>();
                    for (Map.Entry<Long, Double> e : top) {
                        tuples.add(new org.springframework.data.redis.core.DefaultTypedTuple<>(
                                String.valueOf(e.getKey()), e.getValue()));
                    }
                    stringRedisTemplate.opsForZSet().add(tmpKey, tuples);
                    stringRedisTemplate.expire(tmpKey, java.time.Duration.ofHours(24));
                    stringRedisTemplate.rename(tmpKey, key);
                    // 已有相似结果时清除旧空标记，避免在线路径误判无相似
                    stringRedisTemplate.delete(emptyPrefix + pid);
                } catch (Exception ex) {
                    try {
                        stringRedisTemplate.delete(tmpKey);
                    } catch (Exception cleanupEx) {
                        log.debug("[推荐-全量计算] 清理相似缓存临时键失败 tmpKey={}", tmpKey, cleanupEx);
                    }
                    throw ex;
                }
                written++;
            } catch (Exception e) {
                failed++;
                log.warn("[推荐-全量计算] 回写相似商品缓存失败 productId={}（继续其余商品，在线请求将回退实时计算）", pid, e);
            }
        }
        log.info("[推荐-全量计算] 回写相似商品缓存 {} 个商品，空标记 {} 个，失败 {} 个", written, markedEmpty, failed);
    }

    /**
     * 将评分映射转换为 RecommendResult 列表（过滤下架商品 + 类目打散重排，取 Top-N）。
     *
     * <p>重排规则（多样性控制，以"页"= {@link #PAGE_SIZE} 条为单位生效）：
     * <ol>
     *   <li>同一二级分类的商品在列表中连续出现不超过 {@link #MAX_CONSECUTIVE_SAME_CATEGORY} 个；</li>
     *   <li>同一二级分类在单页的占比不超过 {@link #MAX_CATEGORY_SHARE}；</li>
     *   <li>约束无法满足（候选池不足）时，按分数从高到低顺延补位，保证推荐条数不缩水。</li>
     * </ol>
     */
    private List<RecommendResult> buildResults(Long userId,
                                                Map<Long, Double> scores,
                                                Map<Long, Product> productMap,
                                                int algorithmType) {
        // 1. 先过滤下架/缺失商品（避免"先截断再过滤"导致列表不足 N 条）
        List<Map.Entry<Long, Double>> candidates = scores.entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue() > 0)
                .filter(e -> {
                    Product p = productMap.get(e.getKey());
                    return p != null && p.getStatus() != null && p.getStatus() == 1;
                })
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .collect(Collectors.toList());

        // 2. 类目打散重排
        List<Map.Entry<Long, Double>> selected = diversifyByCategory(candidates, productMap, RECOMMEND_NUM);

        // 3. 构建推荐结果（按打散后的顺序写入 sort_order = 1,2,...）
        List<RecommendResult> results = new ArrayList<>(selected.size());
        for (Map.Entry<Long, Double> e : selected) {
            Product p = productMap.get(e.getKey());
            RecommendResult r = new RecommendResult();
            r.setUserId(userId);
            r.setProductId(p.getId());
            r.setAlgorithmType(algorithmType);
            r.setScore(safeScore(e.getValue()));
            results.add(r);
        }
        applySortOrder(results);
        return results;
    }

    /**
     * 类目打散重排（多样性控制）。
     *
     * <p>输入为已按分数降序排列的候选商品，输出为满足多样性约束的前 {@code limit} 条。
     * 约束以"页"（{@link #PAGE_SIZE} 条）为单位生效：每一页独立满足
     * "同二级分类连续 ≤2 + 单页占比 ≤40%"，因此前端按页轮换展示时每一页都具备多样性。
     *
     * <p>贪心策略：每轮从剩余候选中取分数最高且不违反当前页约束的商品；若当前页所有剩余候选
     * 都会违反约束，则直接取分数最高者顺延补位（保证不因多样性约束而少推荐）。
     *
     * @param sorted     已按分数降序排列的候选（productId → score）
     * @param productMap 商品详情映射（用于取 category_id）
     * @param limit      目标条数（生成池大小）
     */
    private List<Map.Entry<Long, Double>> diversifyByCategory(List<Map.Entry<Long, Double>> sorted,
                                                              Map<Long, Product> productMap,
                                                              int limit) {
        List<Map.Entry<Long, Double>> selected = new ArrayList<>();
        if (sorted == null || sorted.isEmpty() || limit <= 0) {
            return selected;
        }
        List<Map.Entry<Long, Double>> remaining = new ArrayList<>(sorted);
        while (selected.size() < limit && !remaining.isEmpty()) {
            int pageLimit = Math.min(PAGE_SIZE, limit - selected.size());
            selected.addAll(diversifyOnePage(remaining, productMap, pageLimit));
        }
        return selected;
    }

    /**
     * 从剩余候选中贪心选出一页（会从 {@code remaining} 中移除已选商品）。
     */
    private List<Map.Entry<Long, Double>> diversifyOnePage(List<Map.Entry<Long, Double>> remaining,
                                                           Map<Long, Product> productMap,
                                                           int pageLimit) {
        List<Map.Entry<Long, Double>> page = new ArrayList<>();
        // 单页同一分类条数上限：max(连续上限, ceil(占比上限 × 页大小))
        int maxPerCategory = Math.max(MAX_CONSECUTIVE_SAME_CATEGORY,
                (int) Math.ceil(MAX_CATEGORY_SHARE * pageLimit));
        Map<Long, Integer> categoryCount = new HashMap<>();

        while (page.size() < pageLimit && !remaining.isEmpty()) {
            int pick = -1;
            for (int i = 0; i < remaining.size(); i++) {
                Long categoryId = categoryIdOf(remaining.get(i).getKey(), productMap);
                if (categoryCount.getOrDefault(categoryId, 0) >= maxPerCategory) {
                    continue; // 单页占比已超限
                }
                if (breaksConsecutiveRule(page, categoryId, productMap)) {
                    continue; // 会造成同分类连续超过上限
                }
                pick = i;
                break;
            }
            if (pick < 0) {
                pick = 0; // 当前页无法满足约束 → 按分数顺延补位
            }
            Map.Entry<Long, Double> chosen = remaining.remove(pick);
            categoryCount.merge(categoryIdOf(chosen.getKey(), productMap), 1, Integer::sum);
            page.add(chosen);
        }
        return page;
    }

    /**
     * 判断候选商品是否会打破"同分类连续不超过上限"的约束。
     */
    private boolean breaksConsecutiveRule(List<Map.Entry<Long, Double>> selected,
                                          Long categoryId,
                                          Map<Long, Product> productMap) {
        int size = selected.size();
        if (size < MAX_CONSECUTIVE_SAME_CATEGORY) {
            return false;
        }
        for (int i = size - MAX_CONSECUTIVE_SAME_CATEGORY; i < size; i++) {
            if (!categoryId.equals(categoryIdOf(selected.get(i).getKey(), productMap))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 取商品所属二级分类 id（缺失时返回 -1，视为独立分类）。
     */
    private Long categoryIdOf(Long productId, Map<Long, Product> productMap) {
        Product p = productMap.get(productId);
        return (p != null && p.getCategoryId() != null) ? p.getCategoryId() : -1L;
    }

    /**
     * 按最大值归一化到 (0, 1]：{@code score / max}。
     *
     * <p>审计修复（P2）：原 min-max 归一化会把最低分候选归零，而下游 {@code buildResults}
     * 过滤条件是 {@code score > 0}，导致"有正相似度但排最后"的候选被静默丢弃（列表少条）。
     * 改为最大值归一化后，任何正分候选归一化后仍 &gt; 0，不会丢失。</p>
     *
     * <p>所有值 ≤ 0 或非有限数时统一返回 0.5（避免除零 / NaN 扩散）。</p>
     */
    private Map<Long, Double> normalizeScores(Map<Long, Double> scores) {
        Map<Long, Double> result = new HashMap<>();
        if (scores == null || scores.isEmpty()) {
            return result;
        }
        double max = scores.values().stream()
                .filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue)
                .filter(Double::isFinite)
                .max().orElse(0.0);
        if (max <= 0 || !Double.isFinite(max)) {
            for (Long pid : scores.keySet()) {
                result.put(pid, 0.5);
            }
            return result;
        }
        for (Map.Entry<Long, Double> e : scores.entrySet()) {
            double val = e.getValue() != null && Double.isFinite(e.getValue()) ? e.getValue() : 0.0;
            result.put(e.getKey(), Math.max(val, 0.0) / max);
        }
        return result;
    }

    /**
     * 为指定用户增量计算推荐结果（替换该用户旧记录）。
     *
     * <p>用于"用户购买后准实时刷新"场景（12-核心算法设计文档.md §9.2）。</p>
     *
     * <p>审计修复（P1-2）：移除方法级 {@code @Transactional}。本方法要加载全量行为并构建
     * UserCF/ItemCF 两张相似度矩阵（纯内存计算），包在事务里只会长时间占用数据库连接与行锁；
     * "清旧 + 写新"收敛到 {@link RecommendResultService#replaceForUser(Long, List)} 的短事务。</p>
     */
    public void calculateForUser(Long userId) {
        long start = System.currentTimeMillis();
        log.info("[推荐-单用户计算] 用户={} 开始", userId);

        // 1. 加载该用户行为
        List<UserBehavior> userBehaviors = userBehaviorMapper.selectList(
                new LambdaQueryWrapper<UserBehavior>()
                        .eq(UserBehavior::getUserId, userId)
                        .in(UserBehavior::getBehaviorType, 1, 2, 3, 4)
        );

        Map<Long, Map<Long, Double>> userMatrix = buildRatingMatrix(userBehaviors);
        Map<Long, Double> userRatings = userMatrix.get(userId);
        if (userRatings == null || userRatings.isEmpty()) {
            log.info("[推荐-单用户计算] 用户={} 无行为数据，跳过", userId);
            return;
        }

        List<Product> allProducts = productMapper.selectList(
                new LambdaQueryWrapper<Product>()
                        .eq(Product::getStatus, 1)
                        .eq(Product::getIsDeleted, 0)
        );
        Map<Long, Product> productMap = allProducts.stream()
                .collect(Collectors.toMap(Product::getId, p -> p));

        // F-17 修复：优先复用离线评分矩阵，只重算目标用户涉及的相似度行
        // （目标用户的 UserCF 行 + 其交互商品的 ItemCF 行），不再为一个用户全表加载行为并重建双矩阵。
        // 下游 buildUserResults 只消费这两部分（computeUserCFScore 取目标用户行、
        // computeItemCFScore 取用户交互商品行），与全量计算结果口径一致。
        Map<Long, Map<Long, Double>> cachedMatrix = cachedMatrixWithUser(userId, userRatings);
        if (cachedMatrix != null) {
            Map<Long, Map<Long, Double>> userSim = Map.of(userId,
                    computeUserSimilarityRow(cachedMatrix, userId, true));
            Map<Long, Map<Long, Double>> itemSim = computeItemSimilarityRows(
                    cachedMatrix, userRatings.keySet(), true);
            List<RecommendResult> cachedResults = buildUserResults(
                    userId, userRatings, cachedMatrix, userSim, itemSim, allProducts, productMap, null);
            persistForUser(userId, cachedResults, start);
            log.info("[推荐-单用户计算] 用户={} 复用离线矩阵完成（未全表加载行为）", userId);
            return;
        }

        // 2. 缓存缺失/过期时回退全量加载（R3: 加阈值检查，超量记录告警），并回填矩阵缓存
        List<UserBehavior> allBehaviors = loadAllBehaviorsPaged();
        if (allBehaviors.size() > 100_000) {
            log.warn("[推荐-单用户计算] 全量行为数据 {} 条，单用户增量计算可能性能不足，建议使用全量重算定时任务", allBehaviors.size());
        }
        Map<Long, Map<Long, Double>> fullMatrix = buildRatingMatrix(allBehaviors);
        cacheRatingMatrix(fullMatrix);

        Map<Long, Map<Long, Double>> userSim = computeUserSimilarity(fullMatrix, true);
        Map<Long, Map<Long, Double>> itemSim = computeItemSimilarity(fullMatrix, true);

        // 3. 根据行为数选择策略
        List<RecommendResult> results = buildUserResults(
                userId, userRatings, fullMatrix, userSim, itemSim, allProducts, productMap, null);

        // 4. 短事务落库（先删旧数据再批量插入）
        // 缓存清理统一由 RecommendService.evictUserRecommendCache 负责（由调用方在重算后触发），
        // 此处不再重复实现，避免两处逻辑漂移与循环依赖。
        persistForUser(userId, results, start);
    }

    /**
     * 审计修复（P1-2）：批量增量重算。
     *
     * <p>原增量任务对每个活跃用户各调一次 {@link #calculateForUser(Long)}，
     * N 个用户要重复 N 次全表扫描 user_behavior 并重建相似度矩阵（O(N²)）；
     * 本方法只加载一次行为数据、只构建一次全局相似度矩阵，然后逐用户生成并各自短事务落库。</p>
     *
     * <p>单用户失败不阻断整批（次日全量任务兜底）。</p>
     *
     * @param activeUserIds 需要重算的活跃用户
     */
    public void calculateForUsers(Set<Long> activeUserIds) {
        if (activeUserIds == null || activeUserIds.isEmpty()) {
            log.info("[推荐-批量增量] 无活跃用户，跳过");
            return;
        }
        long start = System.currentTimeMillis();
        log.info("[推荐-批量增量] 活跃用户={} 开始", activeUserIds.size());

        // 1. 单次加载全量行为 + 构建评分矩阵
        // 第6批 P1-12：统一走分页加载，避免全表 selectList 一次性拉回导致 OOM
        List<UserBehavior> allBehaviors = loadAllBehaviorsPaged();
        if (allBehaviors.size() > 100_000) {
            log.warn("[推荐-批量增量] 全量行为数据 {} 条，建议优先使用全量重算定时任务", allBehaviors.size());
        }
        Map<Long, Map<Long, Double>> fullMatrix = buildRatingMatrix(allBehaviors);
        // F-17 修复：批量增量矩阵同样入缓存，供后续单用户刷新复用
        cacheRatingMatrix(fullMatrix);

        // 2. 单次加载上架商品 + 构建全局相似度矩阵（UserCF/ItemCF 各一次）
        List<Product> allProducts = productMapper.selectList(
                new LambdaQueryWrapper<Product>()
                        .eq(Product::getStatus, 1)
                        .eq(Product::getIsDeleted, 0)
        );
        Map<Long, Product> productMap = allProducts.stream()
                .collect(Collectors.toMap(Product::getId, p -> p));
        Map<Long, Map<Long, Double>> userSim = computeUserSimilarity(fullMatrix, true);
        Map<Long, Map<Long, Double>> itemSim = computeItemSimilarity(fullMatrix, true);
        List<Map.Entry<Long, Double>> hotRank = computeHotRank(allProducts, fullMatrix);

        // 3. 逐用户生成 + 短事务落库
        int success = 0;
        int skipped = 0;
        int failed = 0;
        for (Long userId : activeUserIds) {
            if (userId == null) {
                continue;
            }
            Map<Long, Double> userRatings = fullMatrix.get(userId);
            if (userRatings == null || userRatings.isEmpty()) {
                skipped++;
                continue;
            }
            try {
                List<RecommendResult> results = buildUserResults(
                        userId, userRatings, fullMatrix, userSim, itemSim, allProducts, productMap, hotRank);
                persistForUser(userId, results, System.currentTimeMillis());
                success++;
            } catch (Exception e) {
                failed++;
                log.warn("[推荐-批量增量] 用户={} 计算失败（全量任务次日兜底）", userId, e);
            }
        }
        log.info("[推荐-批量增量] 完成：成功={} 跳过={} 失败={} 总耗时={}ms",
                success, skipped, failed, System.currentTimeMillis() - start);
    }

    /**
     * 按行为数选择策略生成单个用户的推荐结果（混合推荐 / 冷启动）。
     *
     * @param hotRank 预计算好的热门排序；为 null 时按需计算（单用户场景）
     */
    private List<RecommendResult> buildUserResults(Long userId,
                                                    Map<Long, Double> userRatings,
                                                    Map<Long, Map<Long, Double>> ratingMatrix,
                                                    Map<Long, Map<Long, Double>> userSim,
                                                    Map<Long, Map<Long, Double>> itemSim,
                                                    List<Product> allProducts,
                                                    Map<Long, Product> productMap,
                                                    List<Map.Entry<Long, Double>> hotRank) {
        if (userRatings.size() < T_LOW) {
            List<Map.Entry<Long, Double>> hot = hotRank != null ? hotRank : computeHotRank(allProducts, ratingMatrix);
            return buildColdStartResults(userId, userRatings, itemSim, hot, productMap);
        }
        return buildHybridResults(userId, userRatings, ratingMatrix, userSim, itemSim, productMap);
    }

    /**
     * 审计修复（P1-2）：单用户"清旧 + 写新"落库，委托给 RecommendResultService 的短事务方法。
     */
    private void persistForUser(Long userId, List<RecommendResult> results, long start) {
        if (results == null || results.isEmpty()) {
            log.info("[推荐-单用户计算] 用户={} 无推荐结果", userId);
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        for (RecommendResult r : results) {
            r.setGenerateTime(now);
        }
        recommendResultService.replaceForUser(userId, results);
        log.info("[推荐-单用户计算] 用户={} 生成{}条推荐，耗时={}ms",
                userId, results.size(), System.currentTimeMillis() - start);
    }

    /**
     * 计算指定商品的 Top-N 相似商品（ItemCF 余弦相似度，实时计算）。
     *
     * <p>用于"相似商品推荐"查询接口。构建商品评分向量（用户维度），
     * 计算目标商品与其他商品的余弦相似度，按相似度降序返回 Top-N。
     *
     * @param productId 目标商品 ID
     * @param topN      返回数量上限
     * @return 有序映射：商品ID → 相似度（0~1），按相似度降序；目标商品无行为数据时返回空
     */
    public Map<Long, Double> computeSimilarProducts(Long productId, int topN) {
        // 第6批 P1-12：统一复用 batch 实现（分页加载行为 + IUF 活跃用户惩罚 1/ln(1+|N(u)|)），
        // 避免实时相似商品与离线缓存/批量接口口径不一致
        Map<Long, Map<Long, Double>> batch =
                computeSimilarProductsBatch(Collections.singleton(productId), topN);
        Map<Long, Double> topResults = batch.get(productId);
        if (topResults == null) {
            return Collections.emptyMap();
        }
        log.info("[推荐-相似商品] 商品={} 计算出{}个相似商品", productId, topResults.size());
        return topResults;
    }

    /**
     * 第6批 P1-12：分页加载全量有效行为数据（游标稳定排序 user_id + id），
     * 供在线/增量/相似商品等路径复用，避免 4 处无分页 selectList 拉全表。
     */
    private List<UserBehavior> loadAllBehaviorsPaged() {
        return loadAllBehaviorsPaged(1000, 500_000L);
    }

    /**
     * 第10批 P1：游标分页加载行为数据（关闭 COUNT(*)），每批固定取第 1 页（OFFSET 恒为 0），
     * 彻底消除深度 OFFSET 的 O(N²) 扫描。保留 selectPage 调用以兼容分页插件对 maxLimit 的截断，
     * 并用实际生效的 page.getSize() 判断续页。
     *
     * <p>F-17 修复：加载方向由 id 升序改为 (create_time, id) 倒序的复合游标。原实现升序加载、
     * 超过 maxRows 截断，保留的是最旧的 50 万条——行为量超限后新行为永远进不了矩阵，
     * 推荐冻结在旧数据。倒序加载后截断保留最近 maxRows 条；评分矩阵构建与加载顺序无关，
     * 时间衰减仍按 create_time 计算，不受影响。</p>
     */
    private List<UserBehavior> loadAllBehaviorsPaged(int requestedPageSize, long maxRows) {
        List<UserBehavior> allBehaviors = new ArrayList<>();
        long lastId = Long.MAX_VALUE;
        LocalDateTime lastCreateTime = null;
        boolean firstPage = true;
        while (true) {
            LambdaQueryWrapper<UserBehavior> qw = new LambdaQueryWrapper<UserBehavior>()
                    .in(UserBehavior::getBehaviorType, 1, 2, 3, 4)
                    .orderByDesc(UserBehavior::getCreateTime)
                    .orderByDesc(UserBehavior::getId);
            if (!firstPage) {
                if (lastCreateTime != null) {
                    // 复合游标：(create_time, id) 严格小于上一批末行，保证倒序分页不重不漏
                    LocalDateTime cursorTime = lastCreateTime;
                    long cursorId = lastId;
                    qw.and(w -> w.lt(UserBehavior::getCreateTime, cursorTime)
                            .or()
                            .eq(UserBehavior::getCreateTime, cursorTime)
                            .lt(UserBehavior::getId, cursorId));
                } else {
                    // 上一批末行无 create_time（异常数据）时退化为 id 游标
                    qw.lt(UserBehavior::getId, lastId);
                }
            }
            Page<UserBehavior> page = new Page<>(1, requestedPageSize, false);
            Page<UserBehavior> result = userBehaviorMapper.selectPage(page, qw);
            List<UserBehavior> pageData = result != null ? result.getRecords() : null;
            if (pageData == null || pageData.isEmpty()) {
                break;
            }
            allBehaviors.addAll(pageData);
            if (allBehaviors.size() >= maxRows) {
                log.warn("[推荐-分页加载] 行为数据达到阈值 {}，保留最近 {} 条提前终止加载", maxRows, maxRows);
                break;
            }
            long actualSize = result.getSize();
            int effectivePageSize = actualSize > 0 ? (int) actualSize : requestedPageSize;
            if (pageData.size() < effectivePageSize) {
                break;
            }
            UserBehavior last = pageData.get(pageData.size() - 1);
            if (!cursorProgressed(firstPage, last, lastCreateTime, lastId)) {
                // 测试桩/异常数据游标未前进时停止，避免死循环
                break;
            }
            lastId = last.getId();
            lastCreateTime = last.getCreateTime();
            firstPage = false;
        }
        // 倒序加载下截断保留最近 maxRows 条（末批可能整页带入而超限）
        if (allBehaviors.size() > maxRows) {
            return new ArrayList<>(allBehaviors.subList(0, (int) Math.min(maxRows, Integer.MAX_VALUE)));
        }
        return allBehaviors;
    }

    /** F-17 修复：倒序复合游标是否严格前进（(create_time, id) 字典序变小）。 */
    private static boolean cursorProgressed(boolean firstPage, UserBehavior last,
                                            LocalDateTime lastCreateTime, long lastId) {
        if (last == null || last.getId() == null) {
            return false;
        }
        if (firstPage) {
            return true;
        }
        if (lastCreateTime != null && last.getCreateTime() != null) {
            return last.getCreateTime().isBefore(lastCreateTime)
                    || (last.getCreateTime().equals(lastCreateTime) && last.getId() < lastId);
        }
        return last.getId() < lastId;
    }

    /**
     * 审计修复（P1-3）：批量计算多个种子商品的 Top-N 相似商品。
     *
     * <p>原 {@code RecommendService.behaviorBased()} 对每个种子商品各调一次
     * {@link #computeSimilarProducts(Long, int)}，单次请求最多触发 10 次 user_behavior 全表扫描；
     * 本方法只加载一次行为数据、只构建一次 ItemCF 相似度矩阵（统一启用 IUF 活跃用户惩罚，
     * 与离线回写 {@code recommend:similar:{pid}} 的口径一致），再按种子商品取 Top-N。</p>
     *
     * @param productIds 种子商品集合
     * @param topN       每个种子商品返回的相似商品数上限
     * @return 种子商品 ID → （相似商品 ID → 相似度，按相似度降序）；无相似结果的种子返回空映射
     */
    public Map<Long, Map<Long, Double>> computeSimilarProductsBatch(Set<Long> productIds, int topN) {
        Map<Long, Map<Long, Double>> result = new LinkedHashMap<>();
        if (productIds == null || productIds.isEmpty()) {
            return result;
        }
        // F-17 修复：优先复用离线矩阵，只算种子商品的相似度行，不再每次在线请求全表加载行为重建矩阵
        Map<Long, Map<Long, Double>> itemSimilarity;
        Map<Long, Map<Long, Double>> cachedMatrix = freshCachedMatrix();
        if (cachedMatrix != null) {
            itemSimilarity = computeItemSimilarityRows(cachedMatrix, productIds, true);
        } else {
            List<UserBehavior> allBehaviors = loadAllBehaviorsPaged();
            if (allBehaviors.isEmpty()) {
                for (Long pid : productIds) {
                    if (pid != null) {
                        result.put(pid, Collections.emptyMap());
                    }
                }
                return result;
            }
            Map<Long, Map<Long, Double>> ratingMatrix = buildRatingMatrix(allBehaviors);
            cacheRatingMatrix(ratingMatrix);
            itemSimilarity = computeItemSimilarity(ratingMatrix, true);
        }

        for (Long pid : productIds) {
            if (pid == null) {
                continue;
            }
            Map<Long, Double> sims = itemSimilarity.get(pid);
            if (sims == null || sims.isEmpty()) {
                result.put(pid, Collections.emptyMap());
                continue;
            }
            Map<Long, Double> top = new LinkedHashMap<>();
            sims.entrySet().stream()
                    // 排除种子商品自身（C-02 回归口径）
                    .filter(e -> e.getValue() != null && e.getValue() > 0 && !pid.equals(e.getKey()))
                    .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                    .limit(Math.max(topN, 0))
                    .forEach(e -> top.put(e.getKey(), e.getValue()));
            result.put(pid, top);
        }
        log.info("[推荐-相似商品] 批量计算 {} 个种子商品完成", result.size());
        return result;
    }
}
