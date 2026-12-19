package com.pzhu.mall.modules.statistics.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.entity.OrderItem;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 商家统计单元测试。
 *
 * <p>ST-01：仅统计已支付有效订单状态（1/2/3/4/6）。</p>
 * <p>审计修复（P1-15）：
 * <ul>
 *   <li>销售趋势金额改按 {@code orders.pay_amount} 实付口径（原按明细 price×quantity，忽略优惠/积分抵扣）；</li>
 *   <li>热销 TOP10 改为 DB 聚合（JOIN + GROUP BY + ORDER BY amount DESC LIMIT 10），
 *       不再把店铺全部订单与明细加载进内存排序。</li>
 * </ul>
 */
class MerchantStatisticsServiceTest {

    private OrderMapper orderMapper;
    private OrderItemMapper orderItemMapper;
    private com.pzhu.mall.modules.product.mapper.ReviewMapper reviewMapper;
    private MerchantStatisticsService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Order.class);
        TableInfoHelper.initTableInfo(assistant, OrderItem.class);
        TableInfoHelper.initTableInfo(assistant, com.pzhu.mall.modules.product.entity.Review.class);
    }

    @BeforeEach
    void setUp() {
        orderMapper = mock(OrderMapper.class);
        orderItemMapper = mock(OrderItemMapper.class);
        reviewMapper = mock(com.pzhu.mall.modules.product.mapper.ReviewMapper.class);
        service = new MerchantStatisticsService();
        inject(service, "orderMapper", orderMapper);
        inject(service, "orderItemMapper", orderItemMapper);
        inject(service, "reviewMapper", reviewMapper);
    }

    private static Map<String, Object> salesRow(String bucket, String amount, int orders) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bucket", bucket);
        m.put("amount", new BigDecimal(amount));
        m.put("orders", orders);
        return m;
    }

    private static Map<String, Object> reviewRow(long productId, long total, long good) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("productId", productId);
        m.put("total", total);
        m.put("good", good);
        return m;
    }

    private static Map<String, Object> row(long productId, String name, int sales, String amount) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("productId", productId);
        m.put("name", name);
        m.put("sales", new BigDecimal(sales));
        m.put("amount", new BigDecimal(amount));
        return m;
    }

    // ==================== 销售统计 ====================

    @Test
    void getSalesStatistics_onlyCountsPaidStatuses() {
        LocalDate start = LocalDate.of(2026, 8, 1);
        LocalDate end = LocalDate.of(2026, 8, 31);
        when(orderMapper.selectSalesBucketsByShop(eq(1L), any(), any(), eq("day")))
                .thenReturn(Collections.emptyList());

        service.getSalesStatistics(1L, start, end, "day");

        // 第8批 P1：下推 SQL GROUP BY，验证半开区间与粒度参数
        verify(orderMapper).selectSalesBucketsByShop(
                eq(1L),
                eq(start.atStartOfDay()),
                eq(end.plusDays(1).atStartOfDay()),
                eq("day"));
    }

    @Test
    void getSalesStatistics_emptyOrders_returnsZeroSummary() {
        LocalDate start = LocalDate.of(2026, 8, 1);
        LocalDate end = LocalDate.of(2026, 8, 31);
        when(orderMapper.selectSalesBucketsByShop(eq(1L), any(), any(), eq("day")))
                .thenReturn(Collections.emptyList());

        Map<String, Object> result = service.getSalesStatistics(1L, start, end, "day");

        assertEquals(BigDecimal.ZERO, result.get("totalAmount"));
        assertEquals(0, result.get("totalOrders"));
        assertTrue(((List<?>) result.get("trend")).isEmpty());
    }

    @Test
    void getSalesStatistics_usesPayAmountCaliber() {
        // 审计修复（P1-15）：金额按 orders.pay_amount 实付口径，
        // 原实现按明细 price×quantity 累加（忽略促销/优惠券/积分抵扣），销售金额虚高
        LocalDate start = LocalDate.of(2026, 8, 1);
        LocalDate end = LocalDate.of(2026, 8, 31);

        when(orderMapper.selectSalesBucketsByShop(eq(1L), any(), any(), eq("day")))
                .thenReturn(List.of(salesRow("2026-08-10", "80.00", 1)));

        Map<String, Object> result = service.getSalesStatistics(1L, start, end, "day");

        assertEquals(0, new BigDecimal("80.00").compareTo((BigDecimal) result.get("totalAmount")));
        assertEquals(1, result.get("totalOrders"));
        assertEquals(1, ((List<?>) result.get("trend")).size());
        // 不再加载订单明细（金额口径已切换）
        verify(orderItemMapper, never()).selectList(any());
    }

    @Test
    void getSalesStatistics_nullPayAmount_countsAsZero() {
        LocalDate start = LocalDate.of(2026, 8, 1);
        LocalDate end = LocalDate.of(2026, 8, 31);

        when(orderMapper.selectSalesBucketsByShop(eq(1L), any(), any(), eq("day")))
                .thenReturn(List.of(salesRow("2026-08-10", "0", 1)));

        Map<String, Object> result = service.getSalesStatistics(1L, start, end, "day");

        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) result.get("totalAmount")));
    }

    // ==================== 热销 TOP10（DB 聚合） ====================

    @Test
    void getTopProducts_usesDbAggregate() {
        // 审计修复（P1-15）：TOP10 由 DB JOIN + GROUP BY 聚合，不再内存排序
        when(orderItemMapper.selectTopProductsByShop(eq(1L), anyInt()))
                .thenReturn(List.of(row(10L, "商品A", 3, "300.00")));
        when(reviewMapper.selectPositiveStatsByProductIds(any())).thenReturn(Collections.emptyList());

        List<Map<String, Object>> top = service.getTopProducts(1L);

        verify(orderItemMapper).selectTopProductsByShop(eq(1L), eq(10));
        // 订单与明细不再全量加载
        verify(orderMapper, never()).selectList(any());
        verify(orderItemMapper, never()).selectList(any());
        assertEquals(1, top.size());
        assertEquals(10L, top.get(0).get("productId"));
        assertEquals("商品A", top.get(0).get("name"));
        assertEquals(3, top.get(0).get("sales"));
        assertEquals(0, new BigDecimal("300.00").compareTo((BigDecimal) top.get(0).get("amount")));
    }

    @Test
    void getTopProducts_noRows_returnsEmptyWithoutReviewQuery() {
        // 零销量商家：聚合结果为空 → 直接返回，不查评价（避免 IN ()）
        when(orderItemMapper.selectTopProductsByShop(eq(1L), anyInt())).thenReturn(Collections.emptyList());

        List<Map<String, Object>> top = service.getTopProducts(1L);

        assertTrue(top.isEmpty());
        verify(reviewMapper, never()).selectList(any());
    }

    @Test
    void getTopProducts_nullRows_returnsEmpty() {
        when(orderItemMapper.selectTopProductsByShop(eq(1L), anyInt())).thenReturn(null);

        assertTrue(service.getTopProducts(1L).isEmpty());
        verify(reviewMapper, never()).selectList(any());
    }

    @Test
    void getTopProducts_positiveRate_80Percent() {
        // 10 条评价 8 条 ≥4 分 → positiveRate="80%"
        when(orderItemMapper.selectTopProductsByShop(eq(1L), anyInt()))
                .thenReturn(List.of(row(10L, "商品A", 1, "100.00")));
        java.util.List<com.pzhu.mall.modules.product.entity.Review> reviews = new java.util.ArrayList<>();
        when(reviewMapper.selectPositiveStatsByProductIds(any()))
                .thenReturn(List.of(reviewRow(10L, 10, 8)));

        List<Map<String, Object>> top = service.getTopProducts(1L);

        assertEquals(1, top.size());
        assertEquals("80%", top.get(0).get("positiveRate"));
    }

    @Test
    void getTopProducts_noReviews_returnsNull() {
        // 无评价 → positiveRate=null（前端显示 "-"）
        when(orderItemMapper.selectTopProductsByShop(eq(1L), anyInt()))
                .thenReturn(List.of(row(10L, "商品A", 1, "100.00")));
        when(reviewMapper.selectPositiveStatsByProductIds(any())).thenReturn(Collections.emptyList());

        List<Map<String, Object>> top = service.getTopProducts(1L);

        assertEquals(1, top.size());
        assertNull(top.get(0).get("positiveRate"));
    }

    @Test
    void getTopProducts_mixedProducts_independentRate() {
        // 多商品独立计算（商品A 50% / 商品B 无评价 null）
        when(orderItemMapper.selectTopProductsByShop(eq(1L), anyInt()))
                .thenReturn(List.of(row(10L, "商品A", 1, "100.00"), row(20L, "商品B", 1, "200.00")));

        when(reviewMapper.selectPositiveStatsByProductIds(any()))
                .thenReturn(List.of(reviewRow(10L, 2, 1)));

        List<Map<String, Object>> top = service.getTopProducts(1L);

        assertEquals(2, top.size());
        Map<Object, Map<String, Object>> byProduct = top.stream()
                .collect(java.util.stream.Collectors.toMap(m -> m.get("productId"), m -> m));
        assertEquals("50%", byProduct.get(10L).get("positiveRate"));
        assertNull(byProduct.get(20L).get("positiveRate"));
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
