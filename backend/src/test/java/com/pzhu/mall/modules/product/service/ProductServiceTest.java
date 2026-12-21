package com.pzhu.mall.modules.product.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.modules.behavior.service.BehaviorService;
import com.pzhu.mall.modules.marketing.service.PromotionService;
import com.pzhu.mall.modules.product.dto.ProductQueryDTO;
import com.pzhu.mall.modules.product.entity.Category;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.mapper.CategoryMapper;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import com.pzhu.mall.modules.statistics.mapper.SearchHistoryMapper;
import com.pzhu.mall.modules.product.vo.ProductVO;
import com.pzhu.mall.security.LoginUserContext;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * ProductService 单元测试（商品创建/详情状态机/列表搜索）。
 * <p>覆盖 docs/32 批次1 的 P-T01~05 用例：P-01 直链校验、P-03 行为视角区分、createWithSkus。</p>
 */
class ProductServiceTest {

    private ProductMapper productMapper;
    private CategoryMapper categoryMapper;
    private SkuMapper skuMapper;
    private SearchHistoryMapper searchHistoryMapper;
    private com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper userBehaviorMapper;
    private com.pzhu.mall.modules.product.mapper.ReviewMapper reviewMapper;
    private BehaviorService behaviorService;
    private PromotionService promotionService;
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;
    private ProductService service;

    @BeforeAll
    static void initTableInfo() {
        // listPage 内部用 LambdaQueryWrapper<Category/Product> 拼条件，单测无 Spring 上下文，
        // 须手动初始化 lambda 缓存；否则本类单独运行或排在其他测试类之前时会抛
        // "can not find lambda cache"（此前靠其他测试类先初始化才偶然通过，属顺序依赖）。
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Category.class);
        TableInfoHelper.initTableInfo(assistant, Product.class);
        // F-15 修复：listPage 消费者视角按 Shop 的 LambdaQueryWrapper 查营业店铺，须初始化其 lambda 缓存
        TableInfoHelper.initTableInfo(assistant, com.pzhu.mall.modules.shop.entity.Shop.class);
    }

    @BeforeEach
    void setUp() {
        productMapper = mock(ProductMapper.class);
        categoryMapper = mock(CategoryMapper.class);
        skuMapper = mock(SkuMapper.class);
        searchHistoryMapper = mock(SearchHistoryMapper.class);
        userBehaviorMapper = mock(com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper.class);
        behaviorService = mock(BehaviorService.class);
        promotionService = mock(PromotionService.class);
        // 2dff4dd 为 ProductService 新增 ReviewMapper 依赖（详情页评分填充），测试须同步注入；
        // avgRatingByProductId 返回 null 时服务端已判空跳过，Mockito 默认返回即可。
        reviewMapper = mock(com.pzhu.mall.modules.product.mapper.ReviewMapper.class);
        service = new ProductService();
        inject(service, "productMapper", productMapper);
        inject(service, "categoryMapper", categoryMapper);
        inject(service, "skuMapper", skuMapper);
        inject(service, "searchHistoryMapper", searchHistoryMapper);
        inject(service, "userBehaviorMapper", userBehaviorMapper);
        inject(service, "reviewMapper", reviewMapper);
        inject(service, "behaviorService", behaviorService);
        inject(service, "promotionService", promotionService);
        // F-15 修复：详情/列表的店铺营业校验，默认任意店铺营业中，具体用例再覆盖冻结/缺失
        shopMapper = mock(com.pzhu.mall.modules.shop.mapper.ShopMapper.class);
        when(shopMapper.selectById(anyLong())).thenAnswer(inv -> activeShop(inv.getArgument(0)));
        inject(service, "shopMapper", shopMapper);
        when(promotionService.matchActive(any())).thenReturn(Collections.emptyList());
    }

    @AfterEach
    void tearDown() {
        LoginUserContext.clear();
    }

    // ==================== createWithSkus ====================

    @Test
    void createWithSkus_insertsProductAndSkus() {
        Product p = new Product();
        p.setId(10L);
        Sku s1 = new Sku();
        Sku s2 = new Sku();
        when(productMapper.insert(any())).thenReturn(1);

        Product result = service.createWithSkus(p, Arrays.asList(s1, s2));

        assertEquals(10L, result.getId());
        verify(productMapper).insert(p);
        verify(skuMapper, times(2)).insert(any(Sku.class));
        // SKU 绑定商品 id 且未删除
        assertEquals(10L, s1.getProductId());
        assertEquals(Integer.valueOf(0), s1.getIsDeleted());
    }

    @Test
    void createWithSkus_nullSkus_insertsProductOnly() {
        Product p = new Product();
        p.setId(11L);

        service.createWithSkus(p, null);

        verify(productMapper).insert(p);
        verify(skuMapper, never()).insert(any(Sku.class));
    }

    // ==================== getDetail（P-01 直链校验 / P-03 行为视角） ====================

    @Test
    void getDetail_productNotFound_throws() {
        when(productMapper.selectById(1L)).thenReturn(null);

        assertThrows(BusinessException.class, () -> service.getDetail(1L, true));
    }

    @Test
    void getDetail_deletedProduct_throws() {
        Product p = new Product();
        p.setId(1L);
        p.setIsDeleted(1);
        when(productMapper.selectById(1L)).thenReturn(p);

        assertThrows(BusinessException.class, () -> service.getDetail(1L, true));
    }

    @Test
    void getDetail_consumerView_offlineProduct_throws() {
        // P-01 修复验证：消费者视角直链访问下架/待审核商品 → 下架错误
        // L-33 修复：查看场景错误码由 PRODUCT_OFFLINE_ORDER(40002,"无法下单") 改为 PRODUCT_OFFLINE(30002)
        Product p = product(1L, 2); // status=2 下架
        when(productMapper.selectById(1L)).thenReturn(p);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.getDetail(1L, true));
        assertEquals(ErrorCode.PRODUCT_OFFLINE.getCode(), ex.getCode());
        // 下架商品不记浏览行为
        verify(behaviorService, never()).record(anyLong(), anyLong(), anyInt());
    }

    @Test
    void getDetail_consumerView_frozenShop_throwsOffline() {
        // F-15：店铺冻结时其上架商品详情同样按已下架处理（30002）
        Product p = product(1L, 1);
        when(productMapper.selectById(1L)).thenReturn(p);
        var frozen = activeShop(5L);
        frozen.setStatus(0);
        when(shopMapper.selectById(5L)).thenReturn(frozen);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.getDetail(1L, true));
        assertEquals(ErrorCode.PRODUCT_OFFLINE.getCode(), ex.getCode());
        verify(behaviorService, never()).record(anyLong(), anyLong(), anyInt());
    }

    @Test
    void getDetail_consumerView_missingShop_throwsOffline() {
        // F-15：店铺查不到（已删除）不再放行（原实现 shop==null 放行、isDeleted 分支为死分支）
        Product p = product(1L, 1);
        when(productMapper.selectById(1L)).thenReturn(p);
        when(shopMapper.selectById(5L)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.getDetail(1L, true));
        assertEquals(ErrorCode.PRODUCT_OFFLINE.getCode(), ex.getCode());
    }

    @Test
    void getDetail_merchantView_frozenShop_stillVisible() {
        // F-15：商家视角不受店铺冻结影响（商家仍需管理自家商品）
        Product p = product(1L, 1);
        when(productMapper.selectById(1L)).thenReturn(p);
        var frozen = activeShop(5L);
        frozen.setStatus(0);
        when(shopMapper.selectById(5L)).thenReturn(frozen);

        assertNotNull(service.getDetail(1L, false));
    }

    @Test
    void getDetail_consumerView_online_recordsBehavior() {
        // P-03 修复验证：仅消费者视角且已登录才记录浏览行为
        LoginUserContext.set(100L, 1);
        Product p = product(1L, 1); // status=1 在售
        when(productMapper.selectById(1L)).thenReturn(p);

        ProductVO vo = service.getDetail(1L, true);

        assertNotNull(vo);
        verify(behaviorService).record(100L, 1L, 1);
    }

    @Test
    void getDetail_merchantView_online_noBehavior() {
        // P-03 修复验证：商家/管理端视角不记录浏览行为（不污染推荐矩阵）
        LoginUserContext.set(200L, 2);
        Product p = product(1L, 1);
        when(productMapper.selectById(1L)).thenReturn(p);

        service.getDetail(1L, false);

        verify(behaviorService, never()).record(anyLong(), anyLong(), anyInt());
    }

    @Test
    void getDetail_consumerView_online_anonymous_noBehavior() {
        // 匿名（未登录）消费者看详情：不记行为（currentUserId 为 null）
        Product p = product(1L, 1);
        when(productMapper.selectById(1L)).thenReturn(p);

        service.getDetail(1L, true);

        verify(behaviorService, never()).record(anyLong(), anyLong(), anyInt());
    }

    @Test
    void getDetail_injectsActivePromotion() {
        Product p = product(1L, 1);
        p.setShopId(5L);
        when(productMapper.selectById(1L)).thenReturn(p);
        com.pzhu.mall.modules.marketing.entity.Promotion promo = new com.pzhu.mall.modules.marketing.entity.Promotion();
        promo.setId(9L);
        when(promotionService.matchActive(5L)).thenReturn(Collections.singletonList(promo));

        ProductVO vo = service.getDetail(1L, true);

        assertNotNull(vo.getActivePromotion());
        assertEquals(9L, ((com.pzhu.mall.modules.marketing.entity.Promotion) vo.getActivePromotion()).getId());
    }

    // ==================== listPage（搜索 + 历史记录） ====================

    @Test
    void listPage_keywordFirstPage_recordsSearchHistory() {
        // 安全修复：仅登录用户记录搜索历史（匿名不再以 userId=0 落库）
        com.pzhu.mall.security.LoginUserContext.set(100L, 1);
        try {
            ProductQueryDTO query = new ProductQueryDTO();
            query.setPageNum(1);
            query.setPageSize(10);
            query.setKeyword("手机");
            Page<Product> page = new Page<>(1, 10);
            page.setRecords(Collections.emptyList());
            page.setTotal(0);
            when(productMapper.selectPage(any(), any())).thenReturn(page);

            PageResult<ProductVO> result = service.listPage(query);

            assertNotNull(result);
            verify(searchHistoryMapper).insert(any());
        } finally {
            com.pzhu.mall.security.LoginUserContext.clear();
        }
    }

    @Test
    void listPage_keywordLaterPage_noDuplicateHistory() {
        // P-08 修复验证：翻页（pageNum>1）不再重复记录搜索历史
        ProductQueryDTO query = new ProductQueryDTO();
        query.setPageNum(3);
        query.setPageSize(10);
        query.setKeyword("手机");
        Page<Product> page = new Page<>(1, 10);
        page.setRecords(Collections.emptyList());
        page.setTotal(0);
        when(productMapper.selectPage(any(), any())).thenReturn(page);

        service.listPage(query);

        verify(searchHistoryMapper, never()).insert(any());
    }

    @Test
    void listPage_filtersByStatusAndPrice() {
        ProductQueryDTO query = new ProductQueryDTO();
        query.setPageNum(1);
        query.setPageSize(10);
        query.setStatus(1);
        query.setMinPrice(new BigDecimal("100"));
        query.setMaxPrice(new BigDecimal("500"));
        Page<Product> page = new Page<>(1, 10);
        page.setRecords(Collections.emptyList());
        page.setTotal(0);
        when(productMapper.selectPage(any(), any())).thenReturn(page);

        service.listPage(query);

        verify(productMapper).selectPage(any(Page.class), any(LambdaQueryWrapper.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listPage_consumerView_filtersByActiveShops() {
        // F-15：消费者列表必须按营业店铺集合过滤（冻结店铺商品不出现在搜索结果）
        ProductQueryDTO query = new ProductQueryDTO();
        query.setPageNum(1);
        query.setPageSize(10);
        query.setStatus(1);
        when(shopMapper.selectList(any())).thenReturn(List.of(activeShop(5L), activeShop(6L)));
        Page<Product> page = new Page<>(1, 10);
        page.setRecords(Collections.emptyList());
        page.setTotal(0);
        when(productMapper.selectPage(any(), any())).thenReturn(page);

        service.listPage(query, true);

        org.mockito.ArgumentCaptor<LambdaQueryWrapper<Product>> captor =
                org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(productMapper).selectPage(any(Page.class), captor.capture());
        String segment = captor.getValue().getSqlSegment();
        assertTrue(segment.toLowerCase().contains("shop_id in"), "实际: " + segment);
        assertTrue(captor.getValue().getParamNameValuePairs().values().containsAll(List.of(5L, 6L)),
                "应按营业店铺集合过滤: " + captor.getValue().getParamNameValuePairs().values());
    }

    @Test
    @SuppressWarnings("unchecked")
    void listPage_consumerView_noActiveShops_returnsEmptyCondition() {
        // F-15：无营业店铺时以恒假条件返回空页（不生成非法空 IN）
        ProductQueryDTO query = new ProductQueryDTO();
        query.setPageNum(1);
        query.setPageSize(10);
        when(shopMapper.selectList(any())).thenReturn(Collections.emptyList());
        Page<Product> page = new Page<>(1, 10);
        page.setRecords(Collections.emptyList());
        page.setTotal(0);
        when(productMapper.selectPage(any(), any())).thenReturn(page);

        service.listPage(query, true);

        org.mockito.ArgumentCaptor<LambdaQueryWrapper<Product>> captor =
                org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(productMapper).selectPage(any(Page.class), captor.capture());
        assertTrue(captor.getValue().getSqlSegment().contains("1 = 0"),
                "实际: " + captor.getValue().getSqlSegment());
    }

    @Test
    void listPage_merchantView_doesNotFilterShops() {
        // F-15：商家视角不过滤店铺状态（冻结后仍能管理自家商品），不查店铺表
        ProductQueryDTO query = new ProductQueryDTO();
        query.setPageNum(1);
        query.setPageSize(10);
        Page<Product> page = new Page<>(1, 10);
        page.setRecords(Collections.emptyList());
        page.setTotal(0);
        when(productMapper.selectPage(any(), any())).thenReturn(page);

        service.listPage(query);

        verify(shopMapper, never()).selectList(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void listPage_topLevelCategory_expandsChildCategories() {
        // 审计修复（P0-7）：商城一级分类点击恒返回 0 商品——商品挂在二级分类下，
        // 必须展开 parent_id = categoryId 的子分类并与自身合并为 IN 查询
        ProductQueryDTO query = new ProductQueryDTO();
        query.setPageNum(1);
        query.setPageSize(10);
        query.setCategoryId(1L); // 一级分类

        Category c1 = new Category();
        c1.setId(11L);
        Category c2 = new Category();
        c2.setId(12L);
        when(categoryMapper.selectList(any())).thenReturn(Arrays.asList(c1, c2));

        Page<Product> page = new Page<>(1, 10);
        page.setRecords(Collections.emptyList());
        page.setTotal(0);
        when(productMapper.selectPage(any(), any())).thenReturn(page);

        service.listPage(query);

        // 查询子分类（parent_id = 1）
        verify(categoryMapper).selectList(any());
        // 商品查询改为 category_id IN (1, 11, 12)
        org.mockito.ArgumentCaptor<LambdaQueryWrapper<Product>> captor =
                org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(productMapper).selectPage(any(Page.class), captor.capture());
        LambdaQueryWrapper<Product> qw = captor.getValue();
        assertTrue(qw.getSqlSegment().toLowerCase().contains("category_id in"),
                "应展开为 IN 查询，实际: " + qw.getSqlSegment());
        var params = qw.getParamNameValuePairs().values();
        assertTrue(params.contains(1L), "应包含一级分类自身: " + params);
        assertTrue(params.contains(11L), "应包含子分类 11: " + params);
        assertTrue(params.contains(12L), "应包含子分类 12: " + params);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listPage_leafCategory_noChildren_stillQueriesSelf() {
        // 边界：二级分类（无子分类）仍按自身查询
        ProductQueryDTO query = new ProductQueryDTO();
        query.setPageNum(1);
        query.setPageSize(10);
        query.setCategoryId(11L);
        when(categoryMapper.selectList(any())).thenReturn(Collections.emptyList());

        Page<Product> page = new Page<>(1, 10);
        page.setRecords(Collections.emptyList());
        page.setTotal(0);
        when(productMapper.selectPage(any(), any())).thenReturn(page);

        service.listPage(query);

        org.mockito.ArgumentCaptor<LambdaQueryWrapper<Product>> captor =
                org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(productMapper).selectPage(any(Page.class), captor.capture());
        LambdaQueryWrapper<Product> qw = captor.getValue();
        // 先渲染 SQL 片段，MP 的 in 参数在渲染时才写入 paramNameValuePairs
        String segment = qw.getSqlSegment();
        assertTrue(segment.toLowerCase().contains("category_id in"), "实际: " + segment);
        assertTrue(qw.getParamNameValuePairs().values().contains(11L),
                "应按自身分类查询: " + qw.getParamNameValuePairs().values());
    }

    // ==================== toVOList（AD-04 批量构建） ====================

    @Test
    void toVOList_nullOrEmpty_returnsEmpty() {
        assertTrue(service.toVOList(null).isEmpty());
        assertTrue(service.toVOList(Collections.emptyList()).isEmpty());
        verify(categoryMapper, never()).selectBatchIds(any());
    }

    @Test
    void toVOList_buildsWithCategoryAndSku() {
        Product p1 = product(1L, 1);
        p1.setCategoryId(7L);
        Product p2 = product(2L, 1);
        p2.setCategoryId(null);
        Category cat = new Category();
        cat.setId(7L);
        cat.setName("数码");
        Sku sku = new Sku();
        sku.setId(11L);
        sku.setProductId(1L);
        when(categoryMapper.selectBatchIds(any())).thenReturn(Collections.singletonList(cat));
        when(skuMapper.selectList(any())).thenReturn(Collections.singletonList(sku));

        var vos = service.toVOList(Arrays.asList(p1, p2));

        assertEquals(2, vos.size());
        // p1 带分类名
        assertEquals("数码", vos.get(0).getCategoryName());
        // p2 无分类
        assertNull(vos.get(1).getCategoryName());
        // 批量加载了 SKU（toVOList 与 toVO 内部各查一次）
        verify(skuMapper, atLeastOnce()).selectList(any());
    }

    // ==================== D-3 搜索历史 ====================

    @Test
    void listSearchHistory_deduplicatesKeywords() {
        // SH-01：去重 + 按时间倒序
        var h1 = new com.pzhu.mall.modules.statistics.entity.SearchHistory();
        h1.setUserId(100L); h1.setKeyword("手机");
        var h2 = new com.pzhu.mall.modules.statistics.entity.SearchHistory();
        h2.setUserId(100L); h2.setKeyword("手机");
        var h3 = new com.pzhu.mall.modules.statistics.entity.SearchHistory();
        h3.setUserId(100L); h3.setKeyword("耳机");
        when(searchHistoryMapper.selectList(any())).thenReturn(List.of(h1, h2, h3));

        List<String> result = service.listSearchHistory(100L, 10);

        assertEquals(2, result.size());
        assertTrue(result.contains("手机"));
        assertTrue(result.contains("耳机"));
    }

    @Test
    void listSearchHistory_anonymous_returnsEmpty() {
        // SH-02：未登录（userId=null）→ 空列表
        assertTrue(service.listSearchHistory(null, 10).isEmpty());
        verify(searchHistoryMapper, never()).selectList(any());
    }

    @Test
    void clearSearchHistory_deletesByUser() {
        // SH-03：清空按用户删除
        service.clearSearchHistory(100L);
        verify(searchHistoryMapper).delete(any());
    }

    // ==================== R-3 商品浏览历史 ====================

    private static com.pzhu.mall.modules.behavior.entity.UserBehavior behavior(Long userId, Long productId) {
        var b = new com.pzhu.mall.modules.behavior.entity.UserBehavior();
        b.setUserId(userId);
        b.setProductId(productId);
        b.setBehaviorType(1);
        return b;
    }

    @Test
    void listBrowseHistory_deduplicatesAndKeepsOrder() {
        // BH-01：浏览历史去重 + 保持最近浏览顺序 + 过滤下架
        when(userBehaviorMapper.selectList(any()))
                .thenReturn(List.of(behavior(100L, 10L), behavior(100L, 10L), behavior(100L, 20L)));
        Product p10 = product(10L, 1);
        Product p20 = product(20L, 1);
        when(productMapper.selectBatchIds(any())).thenReturn(List.of(p10, p20));

        var result = service.listBrowseHistory(100L, 10);

        assertEquals(2, result.size());
        assertEquals(10L, result.get(0).getId());
        assertEquals(20L, result.get(1).getId());
    }

    @Test
    void listBrowseHistory_filtersOfflineProducts() {
        // BH-02：下架商品被过滤
        when(userBehaviorMapper.selectList(any()))
                .thenReturn(List.of(behavior(100L, 10L), behavior(100L, 30L)));
        Product p10 = product(10L, 1);
        Product p30 = product(30L, 0); // 下架
        when(productMapper.selectBatchIds(any())).thenReturn(List.of(p10, p30));

        var result = service.listBrowseHistory(100L, 10);

        assertEquals(1, result.size());
        assertEquals(10L, result.get(0).getId());
    }

    @Test
    void listBrowseHistory_anonymous_returnsEmpty() {
        // BH-03：未登录 → 空
        assertTrue(service.listBrowseHistory(null, 10).isEmpty());
        verify(userBehaviorMapper, never()).selectList(any());
    }

    @Test
    void listBrowseHistory_noRecords_returnsEmpty() {
        // BH-04：无浏览记录 → 空
        when(userBehaviorMapper.selectList(any())).thenReturn(java.util.Collections.emptyList());
        assertTrue(service.listBrowseHistory(100L, 10).isEmpty());
    }

    // ==================== helpers ====================

    private static Product product(Long id, Integer status) {
        Product p = new Product();
        p.setId(id);
        p.setShopId(5L);
        p.setName("商品" + id);
        p.setPrice(new BigDecimal("99.00"));
        p.setStock(10);
        p.setSales(0);
        p.setStatus(status);
        p.setIsDeleted(0);
        return p;
    }

    private static com.pzhu.mall.modules.shop.entity.Shop activeShop(Long id) {
        var s = new com.pzhu.mall.modules.shop.entity.Shop();
        s.setId(id);
        s.setStatus(1);
        s.setIsDeleted(0);
        return s;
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
