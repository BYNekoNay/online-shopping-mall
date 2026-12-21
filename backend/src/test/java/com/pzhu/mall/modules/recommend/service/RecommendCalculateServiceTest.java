package com.pzhu.mall.modules.recommend.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.modules.behavior.entity.UserBehavior;
import com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.recommend.entity.RecommendResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 6.3 RecommendCalculateService 单元测试。
 * <p>用固定评分矩阵手工推导余弦相似度，验证 UserCF/ItemCF 数值正确性
 * （C-01 回归：共同商品循环内重复累加内积会导致相似度膨胀 N 倍），
 * 并验证相似商品接口不返回商品自身（C-02 回归）。</p>
 */
class RecommendCalculateServiceTest {

    private UserBehaviorMapper userBehaviorMapper;
    private RecommendCalculateService service;

    @BeforeEach
    void setUp() {
        userBehaviorMapper = mock(UserBehaviorMapper.class);
        service = new RecommendCalculateService();
        inject(service, "userBehaviorMapper", userBehaviorMapper);
        inject(service, "productMapper", mock(ProductMapper.class));
        inject(service, "recommendResultService", mock(RecommendResultService.class));
    }

    // ==================== UserCF（C-01 回归） ====================

    @Test
    void computeUserSimilarity_fixedMatrix_matchesManualCosine() throws Exception {
        // 固定矩阵（已归一化后的评分）：
        // u1: {p1:1.0, p2:0.5}  |u1| = sqrt(1.25)
        // u2: {p1:0.6, p2:0.8}  |u2| = 1.0
        // u3: {p1:1.0, p3:1.0}  |u3| = sqrt(2)
        Map<Long, Map<Long, Double>> matrix = new HashMap<>();
        matrix.put(1L, ratings(Map.of(101L, 1.0, 102L, 0.5)));
        matrix.put(2L, ratings(Map.of(101L, 0.6, 102L, 0.8)));
        matrix.put(3L, ratings(Map.of(101L, 1.0, 103L, 1.0)));

        Map<Long, Map<Long, Double>> sim = invokeComputeUserSimilarity(matrix);

        // 手工推导：
        // dot(u1,u2) = 1*0.6 + 0.5*0.8 = 1.0 → sim = 1.0 / (sqrt(1.25)*1.0) ≈ 0.894427
        // dot(u1,u3) = 1.0              → sim = 1.0 / (sqrt(1.25)*sqrt(2)) ≈ 0.632456
        // dot(u2,u3) = 0.6              → sim = 0.6 / (1.0*sqrt(2))       ≈ 0.424264
        assertEquals(0.894427191, sim.get(1L).get(2L), 1e-9);
        assertEquals(0.632455532, sim.get(1L).get(3L), 1e-9);
        assertEquals(0.424264069, sim.get(2L).get(3L), 1e-9);
        // 对称性
        assertEquals(sim.get(1L).get(2L), sim.get(2L).get(1L), 1e-12);
        // C-01 回归：相似度必须 <= 1（旧 bug 会因内积重复累加而膨胀，甚至 > 1）
        for (Map<Long, Double> row : sim.values()) {
            for (Double v : row.values()) {
                assertTrue(v <= 1.0 + 1e-9, "余弦相似度不应超过 1，实际=" + v);
            }
        }
    }

    @Test
    void computeUserSimilarity_disjointUsers_absent() throws Exception {
        Map<Long, Map<Long, Double>> matrix = new HashMap<>();
        matrix.put(1L, ratings(Map.of(101L, 1.0)));
        matrix.put(2L, ratings(Map.of(202L, 1.0)));

        Map<Long, Map<Long, Double>> sim = invokeComputeUserSimilarity(matrix);
        assertTrue(sim.getOrDefault(1L, Map.of()).isEmpty());
    }

    // ==================== ItemCF ====================

    @Test
    void computeItemSimilarity_fixedMatrix_matchesManualCosine() throws Exception {
        // 用户-商品矩阵：
        // u1: {p1:1.0, p2:0.5}
        // u2: {p1:0.6, p2:0.8, p3:1.0}
        // 商品向量：p1:{u1:1.0,u2:0.6} p2:{u1:0.5,u2:0.8} p3:{u2:1.0}
        Map<Long, Map<Long, Double>> matrix = new HashMap<>();
        matrix.put(1L, ratings(Map.of(101L, 1.0, 102L, 0.5)));
        matrix.put(2L, ratings(Map.of(101L, 0.6, 102L, 0.8, 103L, 1.0)));

        Map<Long, Map<Long, Double>> sim = invokeComputeItemSimilarity(matrix);

        // 手工推导：
        // |p1| = sqrt(1.36), |p2| = sqrt(0.89), |p3| = 1
        // dot(p1,p2) = 1*0.5 + 0.6*0.8 = 0.98 → sim = 0.98/(sqrt(1.36)*sqrt(0.89)) ≈ 0.890762
        // dot(p1,p3) = 0.6 → sim ≈ 0.6/sqrt(1.36) ≈ 0.514496
        // dot(p2,p3) = 0.8 → sim ≈ 0.8/sqrt(0.89) ≈ 0.847998
        assertEquals(0.890762, sim.get(101L).get(102L), 1e-6);
        assertEquals(0.514496, sim.get(101L).get(103L), 1e-6);
        assertEquals(0.847998, sim.get(102L).get(103L), 1e-6);
        assertEquals(sim.get(101L).get(102L), sim.get(102L).get(101L), 1e-12);
    }

    // ==================== 评分矩阵构建 ====================

    @Test
    void buildRatingMatrix_weightsAndDecayAndNormalization() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        List<UserBehavior> behaviors = new ArrayList<>();
        behaviors.add(behavior(1L, 101L, 3, now));                    // 购买 权重5.0 × 衰减≈1.0
        behaviors.add(behavior(1L, 102L, 1, now));                    // 浏览 权重1.0
        behaviors.add(behavior(1L, 103L, 1, now.minusDays(14)));      // 14天前浏览 → exp(-0.7)
        behaviors.add(behavior(1L, 104L, 2, now));                    // 收藏 权重3.0
        behaviors.add(behavior(null, 105L, 1, now));                  // 脏数据：userId 为空 → 跳过
        behaviors.add(behavior(1L, null, 1, now));                    // 脏数据：productId 为空 → 跳过

        Map<Long, Map<Long, Double>> matrix = invokeBuildRatingMatrix(behaviors);

        Map<Long, Double> u1 = matrix.get(1L);
        assertNotNull(u1);
        assertEquals(4, u1.size());
        // 归一化：最大值(购买≈5.0) → 1.0
        assertEquals(1.0, u1.get(101L), 1e-6);
        // 浏览/购买 = 1/5
        assertEquals(0.2, u1.get(102L), 1e-6);
        // 收藏/购买 = 3/5
        assertEquals(0.6, u1.get(104L), 1e-6);
        // 14 天前浏览：exp(-0.05*14)/5 ≈ 0.496585/5 ≈ 0.099317
        assertEquals(0.099317, u1.get(103L), 1e-4);
        // 脏数据不进入矩阵
        assertFalse(u1.containsKey(105L));
        assertNull(matrix.get(null));
    }

    // ==================== normalizeScores ====================

    @Test
    void normalizeScores_maxNormalization_keepsLowestPositive() throws Exception {
        // 审计修复（P2）：改为最大值归一化 score/max，最低正分不再被归零（原 min-max 会被 buildResults 的 >0 过滤丢弃）
        Map<Long, Double> in = ratings(Map.of(1L, 2.0, 2L, 4.0, 3L, 3.0));
        Map<Long, Double> out = invokeNormalizeScores(in);
        assertEquals(0.5, out.get(1L), 1e-12);
        assertEquals(0.75, out.get(3L), 1e-12);
        assertEquals(1.0, out.get(2L), 1e-12);
        assertTrue(out.get(1L) > 0, "最低正分候选不得被归零");
    }

    @Test
    void normalizeScores_allEqual_returnsOne() throws Exception {
        // 全部相等且 > 0：val/max = 1.0
        Map<Long, Double> out = invokeNormalizeScores(ratings(Map.of(1L, 3.0, 2L, 3.0)));
        assertEquals(1.0, out.get(1L), 1e-12);
        assertEquals(1.0, out.get(2L), 1e-12);
    }

    @Test
    void normalizeScores_allNonPositive_returnsHalf() throws Exception {
        // 全部 ≤ 0（无有效正分）：统一回退 0.5，避免除零 / 全零
        Map<Long, Double> out = invokeNormalizeScores(ratings(Map.of(1L, 0.0, 2L, -1.0)));
        assertEquals(0.5, out.get(1L), 1e-12);
        assertEquals(0.5, out.get(2L), 1e-12);
    }

    @Test
    void normalizeScores_empty_returnsEmpty() throws Exception {
        assertTrue(invokeNormalizeScores(new HashMap<>()).isEmpty());
    }

    // ==================== computeSimilarProducts（C-02 回归） ====================

    @Test
    void computeSimilarProducts_excludesSelfSortedDescending() {
        // 行为（全部浏览、当前时间 → 归一化后均为 1.0）：
        // u1:{p1,p2} u2:{p1,p2,p3} u3:{p1,p4}
        List<UserBehavior> behaviors = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        behaviors.add(behavior(1L, 101L, 1, now));
        behaviors.add(behavior(1L, 102L, 1, now));
        behaviors.add(behavior(2L, 101L, 1, now));
        behaviors.add(behavior(2L, 102L, 1, now));
        behaviors.add(behavior(2L, 103L, 1, now));
        behaviors.add(behavior(3L, 101L, 1, now));
        behaviors.add(behavior(3L, 104L, 1, now));
        stubBehaviors(behaviors);

        Map<Long, Double> result = service.computeSimilarProducts(101L, 10);

        // C-02 回归：结果不得包含目标商品自身
        assertFalse(result.containsKey(101L), "相似商品列表不应包含目标商品自身");
        assertEquals(3, result.size());
        // 手工推导（第6批 P1-12：computeSimilarProducts 统一走 batch，启用 IUF 1/ln(1+|N(u)|)）：
        // p1 向量 {u1:1,u2:1,u3:1}, |p1|=sqrt(3)
        // p2: u1(|N|=2) + u2(|N|=3) → (1/ln3 + 1/ln4)/sqrt(6) ≈ 0.666093
        // p3: u2(|N|=3) → (1/ln4)/sqrt(3) ≈ 0.416470
        // p4: u3(|N|=2) → (1/ln3)/sqrt(3) ≈ 0.525527
        assertEquals(0.666093, result.get(102L), 1e-6);
        assertEquals(0.416470, result.get(103L), 1e-6);
        assertEquals(0.525527, result.get(104L), 1e-6);
        // 降序排列：p2 排第一
        assertEquals(102L, result.keySet().iterator().next());
    }

    @Test
    void computeSimilarProducts_noBehavior_returnsEmpty() {
        stubBehaviors(new ArrayList<>());
        assertTrue(service.computeSimilarProducts(101L, 10).isEmpty());
    }

    @Test
    void computeSimilarProducts_topNLimits() {
        List<UserBehavior> behaviors = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        behaviors.add(behavior(1L, 101L, 1, now));
        behaviors.add(behavior(1L, 102L, 1, now));
        behaviors.add(behavior(2L, 101L, 1, now));
        behaviors.add(behavior(2L, 103L, 1, now));
        behaviors.add(behavior(3L, 101L, 1, now));
        behaviors.add(behavior(3L, 104L, 1, now));
        stubBehaviors(behaviors);

        Map<Long, Double> result = service.computeSimilarProducts(101L, 2);
        assertEquals(2, result.size());
    }

    // ==================== 第 3 批 P1 审计修复回归 ====================

    @Test
    void buildResults_writesSortOrderByDiversifiedOrder() throws Exception {
        // P1-1：类目打散后的顺序必须写入 sort_order（1 起），
        // 否则读取端按 score DESC 会把打散结果还原成原始分数序
        // 候选（按分数降序）：p1/p2/p3 同属分类 A，p4 属分类 B
        Map<Long, Double> scores = new HashMap<>();
        scores.put(1L, 0.9);
        scores.put(2L, 0.8);
        scores.put(3L, 0.7);
        scores.put(4L, 0.6);

        Map<Long, Product> productMap = new HashMap<>();
        productMap.put(1L, onlineProduct(1L, 10L));
        productMap.put(2L, onlineProduct(2L, 10L));
        productMap.put(3L, onlineProduct(3L, 10L));
        productMap.put(4L, onlineProduct(4L, 20L));

        Method m = RecommendCalculateService.class.getDeclaredMethod(
                "buildResults", Long.class, Map.class, Map.class, int.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<RecommendResult> results = (List<RecommendResult>) m.invoke(service, 1L, scores, productMap, 3);

        // 打散后顺序：p1、p2、p4（异类目）、p3 —— 不等于分数降序 p1、p2、p3、p4
        List<Long> order = results.stream().map(RecommendResult::getProductId).toList();
        assertEquals(List.of(1L, 2L, 4L, 3L), order);
        for (int i = 0; i < results.size(); i++) {
            assertEquals(i + 1, results.get(i).getSortOrder(), "sort_order 必须按打散后顺序从 1 连续递增");
        }
    }

    @Test
    void buildResults_nonFiniteScore_degradesToZero() throws Exception {
        // P1-4：Infinity/NaN 分数不得让 BigDecimal 抛 NumberFormatException 打挂整批计算
        Map<Long, Double> scores = new HashMap<>();
        scores.put(1L, Double.POSITIVE_INFINITY);

        Map<Long, Product> productMap = new HashMap<>();
        productMap.put(1L, onlineProduct(1L, 10L));

        Method m = RecommendCalculateService.class.getDeclaredMethod(
                "buildResults", Long.class, Map.class, Map.class, int.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<RecommendResult> results = (List<RecommendResult>) m.invoke(service, 1L, scores, productMap, 3);

        assertEquals(1, results.size());
        assertEquals(0, results.get(0).getScore().compareTo(java.math.BigDecimal.ZERO));
    }

    @Test
    void computeDecay_futureCreateTime_clampedToZero() throws Exception {
        // P1-4：create_time 晚于当前时间（时钟漂移/脏数据）时不得放大分数
        LocalDateTime now = LocalDateTime.now();
        List<UserBehavior> behaviors = new ArrayList<>();
        behaviors.add(behavior(1L, 101L, 1, now));
        behaviors.add(behavior(1L, 102L, 1, now.plusDays(30))); // 未来时间

        Map<Long, Map<Long, Double>> matrix = invokeBuildRatingMatrix(behaviors);

        Map<Long, Double> u1 = matrix.get(1L);
        // 未来行为按"刚刚"处理，与当前时间行为权重一致（归一化后同为 1.0）
        assertEquals(1.0, u1.get(101L), 1e-9);
        assertEquals(1.0, u1.get(102L), 1e-9);
        assertTrue(u1.get(102L) <= 1.0 + 1e-9, "负天数不得把分数放大到 >1");
    }

    @Test
    void calculateForUser_noLongTransaction_writesViaShortTx() throws Exception {
        // P1-2：calculateForUser 不得再带方法级 @Transactional（长事务全表扫描），
        // "清旧 + 写新"必须收敛到 RecommendResultService.replaceForUser 短事务
        Method m = RecommendCalculateService.class.getMethod("calculateForUser", Long.class);
        assertNull(m.getAnnotation(org.springframework.transaction.annotation.Transactional.class),
                "calculateForUser 不应再有方法级 @Transactional（长事务）");

        ProductMapper productMapper = mock(ProductMapper.class);
        RecommendResultService resultService = mock(RecommendResultService.class);
        inject(service, "productMapper", productMapper);
        inject(service, "recommendResultService", resultService);

        LocalDateTime now = LocalDateTime.now();
        List<UserBehavior> behaviors = new ArrayList<>();
        for (long pid = 101; pid <= 106; pid++) {
            behaviors.add(behavior(1L, pid, 1, now)); // 6 个行为 ≥ T_LOW(5) → 混合推荐
            behaviors.add(behavior(2L, pid, 1, now));
        }
        // 用户 3 共同浏览 101 并带来新商品 107/108 → ItemCF 可为用户 1/2 召回候选
        behaviors.add(behavior(3L, 101L, 1, now));
        behaviors.add(behavior(3L, 107L, 1, now));
        behaviors.add(behavior(3L, 108L, 1, now));
        stubBehaviors(behaviors);
        // calculateForUser 仍单用户 selectList 加载该用户行为（全量相似度走分页 selectPage）
        when(userBehaviorMapper.selectList(any())).thenReturn(behaviors);
        when(productMapper.selectList(any())).thenReturn(onlineProducts(101L, 108L));

        service.calculateForUser(1L);

        verify(resultService).replaceForUser(eq(1L), anyList());
        verify(resultService, never()).remove(any());
        verify(resultService, never()).saveBatch(any());
    }

    @Test
    void calculateForUsers_loadsBehaviorsOnce_andPersistsPerUser() {
        // P1-2：批量增量重算只加载一次行为数据、只构建一次相似度矩阵，逐用户短事务落库
        ProductMapper productMapper = mock(ProductMapper.class);
        RecommendResultService resultService = mock(RecommendResultService.class);
        inject(service, "productMapper", productMapper);
        inject(service, "recommendResultService", resultService);

        LocalDateTime now = LocalDateTime.now();
        List<UserBehavior> behaviors = new ArrayList<>();
        for (long pid = 101; pid <= 106; pid++) {
            behaviors.add(behavior(1L, pid, 1, now));
            behaviors.add(behavior(2L, pid, 1, now));
        }
        behaviors.add(behavior(3L, 101L, 1, now));
        behaviors.add(behavior(3L, 107L, 1, now));
        behaviors.add(behavior(3L, 108L, 1, now));
        stubBehaviors(behaviors);
        when(productMapper.selectList(any())).thenReturn(onlineProducts(101L, 108L));

        service.calculateForUsers(new java.util.LinkedHashSet<>(List.of(1L, 2L)));

        // 单次加载行为（不再 N 次全表扫描）
        verify(userBehaviorMapper, times(1)).selectPage(any(Page.class), any());
        // 逐用户短事务落库
        verify(resultService).replaceForUser(eq(1L), anyList());
        verify(resultService).replaceForUser(eq(2L), anyList());
        // 每个用户的 sort_order 从 1 连续递增
        org.mockito.ArgumentCaptor<List<RecommendResult>> captor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(resultService, times(2)).replaceForUser(anyLong(), captor.capture());
        for (List<RecommendResult> results : captor.getAllValues()) {
            assertFalse(results.isEmpty());
            for (int i = 0; i < results.size(); i++) {
                assertEquals(i + 1, results.get(i).getSortOrder());
            }
        }
    }

    @Test
    void computeSimilarProductsBatch_singleLoad_excludesSelfAndRespectsTopN() {
        // P1-3：批量相似计算只加载一次行为矩阵，排除种子商品自身并遵守 topN
        List<UserBehavior> behaviors = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        behaviors.add(behavior(1L, 101L, 1, now));
        behaviors.add(behavior(1L, 102L, 1, now));
        behaviors.add(behavior(2L, 101L, 1, now));
        behaviors.add(behavior(2L, 102L, 1, now));
        behaviors.add(behavior(2L, 103L, 1, now));
        behaviors.add(behavior(3L, 101L, 1, now));
        behaviors.add(behavior(3L, 104L, 1, now));
        stubBehaviors(behaviors);

        Map<Long, Map<Long, Double>> result =
                service.computeSimilarProductsBatch(new java.util.LinkedHashSet<>(List.of(101L, 102L)), 2);

        verify(userBehaviorMapper, times(1)).selectPage(any(Page.class), any());
        assertEquals(2, result.size());
        for (Map.Entry<Long, Map<Long, Double>> e : result.entrySet()) {
            assertFalse(e.getValue().containsKey(e.getKey()), "相似结果不得包含种子商品自身");
            assertTrue(e.getValue().size() <= 2, "必须遵守 topN");
            for (Double v : e.getValue().values()) {
                assertTrue(v <= 1.0 + 1e-9, "余弦相似度不应超过 1");
            }
        }
        assertFalse(result.get(101L).isEmpty());
    }

    @Test
    void computeSimilarProductsBatch_emptySeeds_returnsEmpty() {
        assertTrue(service.computeSimilarProductsBatch(java.util.Collections.emptySet(), 5).isEmpty());
        verify(userBehaviorMapper, never()).selectPage(any(Page.class), any());
    }

    // ==================== F-16 / F-17 回归 ====================

    private List<UserBehavior> stubBehaviorsForCacheReuse() {
        LocalDateTime now = LocalDateTime.now();
        List<UserBehavior> behaviors = new ArrayList<>();
        for (long pid = 101; pid <= 106; pid++) {
            behaviors.add(behavior(1L, pid, 1, now));
            behaviors.add(behavior(2L, pid, 1, now));
        }
        behaviors.add(behavior(3L, 101L, 1, now));
        behaviors.add(behavior(3L, 107L, 1, now));
        behaviors.add(behavior(3L, 108L, 1, now));
        stubBehaviors(behaviors);
        return behaviors;
    }

    @Test
    void calculateForUser_reusesCachedMatrix_withoutReloadingBehaviors() {
        // F-17：批量增量已构建矩阵后，单用户刷新复用缓存矩阵只算该用户，不再全表加载行为
        ProductMapper productMapper = mock(ProductMapper.class);
        RecommendResultService resultService = mock(RecommendResultService.class);
        inject(service, "productMapper", productMapper);
        inject(service, "recommendResultService", resultService);
        List<UserBehavior> behaviors = stubBehaviorsForCacheReuse();
        when(productMapper.selectList(any())).thenReturn(onlineProducts(101L, 108L));
        when(userBehaviorMapper.selectList(any())).thenReturn(behaviors);

        service.calculateForUsers(new java.util.LinkedHashSet<>(List.of(1L, 2L)));
        service.calculateForUser(1L);

        // 行为表只在批量计算时加载一次，单用户刷新走缓存
        verify(userBehaviorMapper, times(1)).selectPage(any(Page.class), any());
        // 用户 1 被落库两次（批量一次 + 单用户刷新一次），且结果非空
        verify(resultService, times(2)).replaceForUser(eq(1L), anyList());
    }

    @Test
    void computeSimilarProductsBatch_reusesCachedMatrix() {
        // F-17：缓存矩阵可用时在线相似批量计算不再全表加载行为
        ProductMapper productMapper = mock(ProductMapper.class);
        inject(service, "productMapper", productMapper);
        inject(service, "recommendResultService", mock(RecommendResultService.class));
        stubBehaviorsForCacheReuse();
        when(productMapper.selectList(any())).thenReturn(onlineProducts(101L, 108L));

        service.calculateForUsers(new java.util.LinkedHashSet<>(List.of(1L)));
        Map<Long, Map<Long, Double>> result =
                service.computeSimilarProductsBatch(new java.util.LinkedHashSet<>(List.of(101L)), 5);

        verify(userBehaviorMapper, times(1)).selectPage(any(Page.class), any());
        assertFalse(result.get(101L).isEmpty(), "复用矩阵应算出相似商品");
        assertFalse(result.get(101L).containsKey(101L), "不得包含种子商品自身");
    }

    @Test
    @SuppressWarnings("unchecked")
    void loadAllBehaviorsPaged_descOrder_keepsMostRecent() throws Exception {
        // F-17：倒序加载 + 截断保留最近 N 条（原升序截断保留最旧数据，新行为进不了矩阵）
        LocalDateTime t1 = LocalDateTime.of(2026, 12, 21, 10, 0);
        UserBehavior b1 = behavior(1L, 101L, 1, t1);
        b1.setId(1L);
        UserBehavior b2 = behavior(1L, 102L, 1, t1.plusMinutes(1));
        b2.setId(2L);
        UserBehavior b3 = behavior(1L, 103L, 1, t1.plusMinutes(2));
        b3.setId(3L);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(userBehaviorMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
            Page<UserBehavior> page = inv.getArgument(0);
            // 数据库按 (create_time, id) 倒序返回：第一页 [b3, b2]，第二页 [b1]
            page.setRecords(calls.getAndIncrement() == 0 ? List.of(b3, b2) : List.of(b1));
            return page;
        });

        Method m = RecommendCalculateService.class.getDeclaredMethod("loadAllBehaviorsPaged", int.class, long.class);
        m.setAccessible(true);
        List<UserBehavior> all = (List<UserBehavior>) m.invoke(service, 2, 100L);
        assertEquals(List.of(3L, 2L, 1L), all.stream().map(UserBehavior::getId).toList());

        // 截断：maxRows=2 时保留最近 2 条而非最旧 2 条
        calls.set(0);
        List<UserBehavior> truncated = (List<UserBehavior>) m.invoke(service, 2, 2L);
        assertEquals(List.of(3L, 2L), truncated.stream().map(UserBehavior::getId).toList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void pruneTopK_keepsHighestScores() throws Exception {
        // F-17：相似度行 Top-K 剪枝保留最高分
        Map<Long, Double> sim = new HashMap<>();
        for (long i = 1; i <= 60; i++) {
            sim.put(i, i / 100.0);
        }
        Method m = RecommendCalculateService.class.getDeclaredMethod("pruneTopK", Map.class, int.class);
        m.setAccessible(true);
        Map<Long, Double> pruned = (Map<Long, Double>) m.invoke(null, sim, 50);
        assertEquals(50, pruned.size());
        assertTrue(pruned.containsKey(60L), "最高分必须保留");
        assertFalse(pruned.containsKey(1L), "最低分应被剪掉");
    }

    @Test
    @SuppressWarnings("unchecked")
    void capUsersByRating_limitsPairingAndKeepsStrongest() throws Exception {
        // F-17：单商品配对用户上限（爆款商品配对数不随用户数平方爆炸）
        Map<Long, Map<Long, Double>> matrix = new HashMap<>();
        List<Long> users = new ArrayList<>();
        for (long u = 1; u <= 501; u++) {
            matrix.put(u, Map.of(9L, u / 1000.0));
            users.add(u);
        }
        Method m = RecommendCalculateService.class.getDeclaredMethod("capUsersByRating", List.class, Map.class, Long.class);
        m.setAccessible(true);
        List<Long> capped = (List<Long>) m.invoke(null, users, matrix, 9L);
        assertEquals(500, capped.size());
        assertTrue(capped.contains(501L), "评分最高的用户必须保留");
        assertFalse(capped.contains(1L), "评分最低的用户应被剪掉");
    }

    @Test
    void writeSimilarCaches_marksEmptyAndIsolatesFailures() throws Exception {
        // F-16：无相似商品写空标记；单商品写失败不中断整批
        var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        var zsetOps = mock(org.springframework.data.redis.core.ZSetOperations.class);
        var valueOps = mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redis.opsForZSet()).thenReturn(zsetOps);
        when(redis.opsForValue()).thenReturn(valueOps);
        // 商品 1 的临时键写入失败（模拟 Redis 抖动），其余商品应继续处理
        doThrow(new RuntimeException("redis jitter")).when(zsetOps)
                .add(argThat((String k) -> k != null && k.startsWith("mall:recommend:similar:1:tmp:")), anySet());
        inject(service, "stringRedisTemplate", redis);

        Map<Long, Map<Long, Double>> similarity = new HashMap<>();
        similarity.put(1L, Map.of(2L, 0.9));
        similarity.put(3L, Map.of());
        Method m = RecommendCalculateService.class.getDeclaredMethod("writeSimilarCaches", Map.class, java.util.Set.class);
        m.setAccessible(true);
        m.invoke(service, similarity, new java.util.LinkedHashSet<>(List.of(1L, 2L, 3L)));

        // 商品 2（无相似条目）与商品 3（空相似）均写空标记，且清掉陈旧相似缓存键
        verify(valueOps).set(eq("mall:recommend:similar:empty:2"), eq("1"), any(java.time.Duration.class));
        verify(valueOps).set(eq("mall:recommend:similar:empty:3"), eq("1"), any(java.time.Duration.class));
        verify(redis).delete("mall:recommend:similar:2");
        verify(redis).delete("mall:recommend:similar:3");
    }

    // ==================== helpers ====================

    private static Product onlineProduct(Long id, Long categoryId) {
        Product p = new Product();
        p.setId(id);
        p.setCategoryId(categoryId);
        p.setStatus(1);
        p.setIsDeleted(0);
        return p;
    }

    private static List<Product> onlineProducts(long from, long to) {
        List<Product> list = new ArrayList<>();
        for (long id = from; id <= to; id++) {
            list.add(onlineProduct(id, 10L));
        }
        return list;
    }

    private static UserBehavior behavior(Long userId, Long productId, int type, LocalDateTime time) {
        UserBehavior b = new UserBehavior();
        b.setUserId(userId);
        b.setProductId(productId);
        b.setBehaviorType(type);
        b.setCreateTime(time);
        return b;
    }

    private static Map<Long, Double> ratings(Map<Long, Double> src) {
        return new HashMap<>(src);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Map<Long, Double>> invokeComputeUserSimilarity(Map<Long, Map<Long, Double>> matrix)
            throws Exception {
        Method m = RecommendCalculateService.class.getDeclaredMethod("computeUserSimilarity", Map.class);
        m.setAccessible(true);
        return (Map<Long, Map<Long, Double>>) m.invoke(service, matrix);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Map<Long, Double>> invokeComputeItemSimilarity(Map<Long, Map<Long, Double>> matrix)
            throws Exception {
        Method m = RecommendCalculateService.class.getDeclaredMethod("computeItemSimilarity", Map.class);
        m.setAccessible(true);
        return (Map<Long, Map<Long, Double>>) m.invoke(service, matrix);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Map<Long, Double>> invokeBuildRatingMatrix(List<UserBehavior> behaviors)
            throws Exception {
        Method m = RecommendCalculateService.class.getDeclaredMethod("buildRatingMatrix", List.class);
        m.setAccessible(true);
        return (Map<Long, Map<Long, Double>>) m.invoke(service, behaviors);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Double> invokeNormalizeScores(Map<Long, Double> scores) throws Exception {
        Method m = RecommendCalculateService.class.getDeclaredMethod("normalizeScores", Map.class);
        m.setAccessible(true);
        return (Map<Long, Double>) m.invoke(service, scores);
    }

        @SuppressWarnings("unchecked")
    private void stubBehaviors(List<UserBehavior> behaviors) {
        when(userBehaviorMapper.selectPage(any(Page.class), any())).thenAnswer(inv -> {
            Page<UserBehavior> page = inv.getArgument(0);
            page.setRecords(behaviors);
            page.setTotal(behaviors.size());
            return page;
        });
    }

    private static void inject(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
