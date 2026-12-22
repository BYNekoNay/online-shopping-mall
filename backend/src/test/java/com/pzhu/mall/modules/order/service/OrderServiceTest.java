package com.pzhu.mall.modules.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.behavior.service.BehaviorService;
import com.pzhu.mall.modules.marketing.service.CouponService;
import com.pzhu.mall.modules.marketing.service.PointsService;
import com.pzhu.mall.modules.order.component.StockService;
import com.pzhu.mall.modules.order.dto.CreateOrderDTO;
import com.pzhu.mall.modules.order.dto.ProductItemDTO;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.entity.OrderItem;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.order.vo.OrderVO;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import com.pzhu.mall.security.LoginUserContext;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * 6.1 OrderService 单元测试。
 * <p>覆盖取消订单（用户/系统）、确认收货、支付的状态机与副作用（库存归还、
 * 优惠券释放、积分扣回/结算、行为记录）。纯 Mockito，不启动 Spring 上下文。</p>
 */
class OrderServiceTest {

    private OrderMapper orderMapper;
    private OrderItemMapper orderItemMapper;
    private StockService stockService;
    private CouponService couponService;
    private PointsService pointsService;
    private SkuMapper skuMapper;
    private ProductMapper productMapper;
    private StringRedisTemplate stringRedisTemplate;
    private BehaviorService behaviorService;
    private com.pzhu.mall.modules.order.mapper.PaymentMapper paymentMapper;
    private com.pzhu.mall.modules.product.service.ReviewService reviewService;
    private com.pzhu.mall.modules.logistics.mapper.LogisticsMapper logisticsMapper;
    private OrderService service;

    @BeforeAll
    static void initTableInfo() {
        // LambdaUpdateWrapper.set()/eq() 通过 lambda 缓存解析列名，
        // 纯单测（无 Spring 容器）必须手动初始化实体 TableInfo，否则抛
        // "can not find lambda cache for this entity"
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Order.class);
        TableInfoHelper.initTableInfo(assistant, OrderItem.class);
    }

    @BeforeEach
    void setUp() {
        orderMapper = mock(OrderMapper.class);
        orderItemMapper = mock(OrderItemMapper.class);
        stockService = mock(StockService.class);
        couponService = mock(CouponService.class);
        pointsService = mock(PointsService.class);
        skuMapper = mock(SkuMapper.class);
        productMapper = mock(ProductMapper.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        behaviorService = mock(BehaviorService.class);
        paymentMapper = mock(com.pzhu.mall.modules.order.mapper.PaymentMapper.class);
        reviewService = mock(com.pzhu.mall.modules.product.service.ReviewService.class);
        logisticsMapper = mock(com.pzhu.mall.modules.logistics.mapper.LogisticsMapper.class);

        service = new OrderService();
        inject(service, "orderMapper", orderMapper);
        inject(service, "orderItemMapper", orderItemMapper);
        inject(service, "stockService", stockService);
        inject(service, "couponService", couponService);
        inject(service, "pointsService", pointsService);
        inject(service, "skuMapper", skuMapper);
        inject(service, "productMapper", productMapper);
        inject(service, "stringRedisTemplate", stringRedisTemplate);
        inject(service, "behaviorService", behaviorService);
        inject(service, "paymentMapper", paymentMapper);
        inject(service, "reviewService", reviewService);
        inject(service, "logisticsMapper", logisticsMapper);

        // pay() 内部注册事务提交后回调，需要激活事务同步（单元测试无真实事务）
        TransactionSynchronizationManager.initSynchronization();

        // M-15 修复验证：pay() 需读取登录上下文做订单归属校验，默认登录用户 100L
        LoginUserContext.set(100L, 1);
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
        LoginUserContext.clear();
    }

    // ==================== cancelOrder ====================

    @Test
    void cancelOrder_success_releasesStockCouponPoints() {
        LoginUserContext.set(100L, 1);

        Order order = pendingOrder(1L, 100L);
        order.setCouponDiscountAmount(new BigDecimal("10.00"));
        order.setPointsDeductAmount(new BigDecimal("5.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        OrderItem withSku = item(1L, 10L, 2L, 1);
        OrderItem noSku = item(2L, 11L, null, 3);
        when(orderItemMapper.selectList(any())).thenReturn(Arrays.asList(withSku, noSku));

        service.cancelOrder(1L);

        // L2-02 修复：库存归还在事务提交后（afterCommit）执行；单元测试无真实提交，
        // 手动触发已注册的事务回调以验证归还逻辑
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);

        // 仅有 skuId 的订单项归还 SKU 级库存
        verify(stockService).rollbackWithCompensation(2L, 1);
        verify(stockService, times(1)).rollbackWithCompensation(anyLong(), anyInt());
        // H-4 修复验证：无 SKU 订单项归还商品级库存
        verify(stockService).rollbackProductWithCompensation(11L, 3);
        verify(stockService, times(1)).rollbackProductWithCompensation(anyLong(), anyInt());
        // 优惠券与积分均释放（H-5 后取消路径返还抵扣积分 refundDeduct，而非 clawback）
        verify(couponService).releaseByOrderId(1L);
        verify(pointsService).refundDeduct(1L);
    }

    @Test
    void cancelOrder_noCouponNoPoints_skipsRelease() {
        LoginUserContext.set(100L, 1);

        Order order = pendingOrder(1L, 100L);
        order.setCouponDiscountAmount(BigDecimal.ZERO);
        order.setPointsDeductAmount(null);
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.emptyList());

        service.cancelOrder(1L);

        verify(couponService, never()).releaseByOrderId(anyLong());
        verify(pointsService, never()).refundDeduct(anyLong());
    }

    @Test
    void cancelOrder_notFound_throws() {
        LoginUserContext.set(100L, 1);
        when(orderMapper.selectById(1L)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.cancelOrder(1L));
        assertEquals(ErrorCode.ORDER_NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void cancelOrder_notOwner_throws() {
        LoginUserContext.set(100L, 1);
        when(orderMapper.selectById(1L)).thenReturn(pendingOrder(1L, 999L));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.cancelOrder(1L));
        assertEquals(ErrorCode.ORDER_NOT_FOUND.getCode(), ex.getCode());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void cancelOrder_statusChangedConcurrently_throws() {
        LoginUserContext.set(100L, 1);
        when(orderMapper.selectById(1L)).thenReturn(pendingOrder(1L, 100L));
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.cancelOrder(1L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(stockService, never()).rollbackWithCompensation(anyLong(), anyInt());
    }

    // ==================== cancelOrderBySystem (H-16) ====================

    @Test
    void cancelOrderBySystem_withoutLoginContext_succeeds() {
        // H-16 修复验证：定时任务线程无登录上下文，系统取消不应依赖 LoginUserContext
        LoginUserContext.clear();

        Order order = pendingOrder(1L, 100L);
        order.setCouponDiscountAmount(new BigDecimal("10.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any()))
                .thenReturn(Collections.singletonList(item(1L, 10L, 2L, 1)));

        assertDoesNotThrow(() -> service.cancelOrderBySystem(1L));

        // L2-02 修复：库存归还在事务提交后（afterCommit）执行，手动触发已注册回调
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);
        verify(stockService).rollbackWithCompensation(2L, 1);
        verify(couponService).releaseByOrderId(1L);
    }

    @Test
    void cancelOrderBySystem_orderNotFound_silentSkip() {
        when(orderMapper.selectById(1L)).thenReturn(null);

        assertDoesNotThrow(() -> service.cancelOrderBySystem(1L));
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void cancelOrderBySystem_alreadyPaid_idempotentSkip() {
        // 订单已被用户支付（原子 UPDATE 影响 0 行）→ 静默跳过，不抛异常、无副作用
        Order order = pendingOrder(1L, 100L);
        order.setStatus(1);
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        assertDoesNotThrow(() -> service.cancelOrderBySystem(1L));
        verify(stockService, never()).rollbackWithCompensation(anyLong(), anyInt());
        verify(couponService, never()).releaseByOrderId(anyLong());
    }

    // ==================== confirmReceive ====================

    @Test
    void confirmReceive_success() {
        LoginUserContext.set(100L, 1);
        Order order = pendingOrder(1L, 100L);
        order.setStatus(2);
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        assertDoesNotThrow(() -> service.confirmReceive(1L));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>> captor =
                ArgumentCaptor.forClass(
                        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        // #30 #8：确认收货仍为 2 -> 4，同时写入 complete_time
        String sqlSet = captor.getValue().getSqlSet();
        assertNotNull(sqlSet);
        assertTrue(sqlSet.contains("complete_time"), "确认收货必须同步写入 complete_time");
        assertTrue(captor.getValue().getParamNameValuePairs().values().stream()
                .anyMatch(v -> v instanceof java.time.LocalDateTime));
    }

    @Test
    void confirmReceive_notShipped_throws() {
        LoginUserContext.set(100L, 1);
        when(orderMapper.selectById(1L)).thenReturn(pendingOrder(1L, 100L)); // status=0

        BusinessException ex = assertThrows(BusinessException.class, () -> service.confirmReceive(1L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
    }

    @Test
    void confirmReceive_concurrentUpdateLost_throws() {
        LoginUserContext.set(100L, 1);
        Order order = pendingOrder(1L, 100L);
        order.setStatus(2);
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.confirmReceive(1L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
    }

    @Test
    void confirmReceive_notOwner_throws() {
        LoginUserContext.set(100L, 1);
        Order order = pendingOrder(1L, 999L);
        order.setStatus(2);
        when(orderMapper.selectById(1L)).thenReturn(order);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.confirmReceive(1L));
        assertEquals(ErrorCode.ORDER_NOT_FOUND.getCode(), ex.getCode());
    }

    // ==================== pay ====================

    @Test
    void pay_success_deductsStockSettlesPointsRecordsBehavior() {
        Order order = pendingOrder(1L, 100L);
        order.setPayAmount(new BigDecimal("199.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        OrderItem item = item(1L, 10L, 2L, 3);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(item));
        when(skuMapper.deductStockForOrder(2L, 3)).thenReturn(true);
        when(productMapper.deductStockUncheckedForOrder(10L, 3)).thenReturn(1);

        service.pay(1L, 1);

        // O-04 修复：商品总库存使用原子 UPDATE 扣减（替代读改写），并发下不漂移
        // F-14 修复：存量订单支付走快照语义扣减（deductStockForOrder，不带 is_deleted 条件），
        // 商家软删 SKU 后存量订单仍可支付
        verify(skuMapper).deductStockForOrder(2L, 3);
        verify(productMapper).deductStockUncheckedForOrder(10L, 3);
        verify(skuMapper, never()).deductStock(anyLong(), anyInt());
        // O-05 修复：支付记录落库
        verify(paymentMapper).insert(any(com.pzhu.mall.modules.order.entity.Payment.class));
        // 积分结算
        verify(pointsService).settleEarn(1L, 100L, new BigDecimal("199.00"));
        // 购买行为（behaviorType=3）已于 OrderGroupProcessor 下单时记录一次，pay() 不再重复记录
        verify(behaviorService, never()).record(100L, 10L, 3);
    }

    @Test
    void pay_productSyncMiss_stillSucceeds() {
        // F-14 修复：商品总库存同步未命中（商品行已不存在）只告警，SKU 账面已扣减，
        // 支付不因此失败（原实现忽略 deductStockUnchecked 返回值，漂移无从发现）
        Order order = pendingOrder(1L, 100L);
        order.setPayAmount(new BigDecimal("199.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any()))
                .thenReturn(Collections.singletonList(item(1L, 10L, 2L, 3)));
        when(skuMapper.deductStockForOrder(2L, 3)).thenReturn(true);
        when(productMapper.deductStockUncheckedForOrder(10L, 3)).thenReturn(0);

        assertDoesNotThrow(() -> service.pay(1L, 1));
        verify(paymentMapper).insert(any(com.pzhu.mall.modules.order.entity.Payment.class));
    }

    @Test
    void pay_statusNotPending_paidStatus_idempotentReturnsPayNo() {
        // #25 N-11：已支付目标状态重复支付幂等成功，返回原支付流水号，不重复写订单/支付记录
        Order order = pendingOrder(1L, 100L);
        order.setStatus(1);
        when(orderMapper.selectById(1L)).thenReturn(order);
        com.pzhu.mall.modules.order.entity.Payment payment =
                new com.pzhu.mall.modules.order.entity.Payment();
        payment.setPayNo("PAY-IDEMPOTENT-001");
        when(paymentMapper.selectOne(any())).thenReturn(payment);

        assertEquals("PAY-IDEMPOTENT-001", service.pay(1L, 1));
        verify(orderMapper, never()).update(any(), any());
        verify(paymentMapper, never()).insert(any(com.pzhu.mall.modules.order.entity.Payment.class));
    }

    @Test
    void pay_cancelledOrRefunded_throwsStatusInvalid() {
        // #25 N-11：已取消(5)/已退款(7) 属于不可支付状态，不能幂等成功
        Order cancelled = pendingOrder(1L, 100L);
        cancelled.setStatus(5);
        when(orderMapper.selectById(1L)).thenReturn(cancelled);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.pay(1L, 1));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void pay_redisIdempotentMarker_throws() {
        when(orderMapper.selectById(1L)).thenReturn(pendingOrder(1L, 100L));
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(true);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.pay(1L, 1));
        assertEquals(ErrorCode.ORDER_ALREADY_PAID.getCode(), ex.getCode());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void pay_redisUnavailable_degradesAndProceeds() {
        // C4 修复验证：Redis 不可用时降级放行，依赖数据库原子更新兜底
        Order order = pendingOrder(1L, 100L);
        order.setPayAmount(new BigDecimal("10.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(stringRedisTemplate.hasKey(anyString())).thenThrow(new RuntimeException("redis down"));
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.emptyList());

        assertDoesNotThrow(() -> service.pay(1L, 1));
        verify(pointsService).settleEarn(eq(1L), eq(100L), any(BigDecimal.class));
    }

    @Test
    void pay_concurrentUpdateLost_throws() {
        when(orderMapper.selectById(1L)).thenReturn(pendingOrder(1L, 100L));
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.pay(1L, 1));
        assertEquals(ErrorCode.ORDER_ALREADY_PAID.getCode(), ex.getCode());
    }

    @Test
    void pay_concurrentUpdateLost_recheckPaid_idempotentReturnsPayNo() {
        // #25 N-11：CAS 竞争失败后复查最新订单已被并发支付，幂等返回原支付流水号
        Order pending = pendingOrder(1L, 100L);
        Order paid = pendingOrder(1L, 100L);
        paid.setStatus(1);
        when(orderMapper.selectById(1L)).thenReturn(pending, paid);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(0);
        com.pzhu.mall.modules.order.entity.Payment payment =
                new com.pzhu.mall.modules.order.entity.Payment();
        payment.setPayNo("PAY-CONCURRENT-002");
        when(paymentMapper.selectOne(any())).thenReturn(payment);

        assertEquals("PAY-CONCURRENT-002", service.pay(1L, 1));
        verify(paymentMapper, never()).insert(any(com.pzhu.mall.modules.order.entity.Payment.class));
    }

    @Test
    void pay_stockNotEnough_throws() {
        Order order = pendingOrder(1L, 100L);
        order.setPayAmount(new BigDecimal("10.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any()))
                .thenReturn(Collections.singletonList(item(1L, 10L, 2L, 3)));
        when(skuMapper.deductStockForOrder(2L, 3)).thenReturn(false);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.pay(1L, 1));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
    }

    @Test
    void pay_noSkuItem_deductsProductStock() {
        // H-4 修复验证：单规格商品（订单项 skuId 为空）支付时走商品级原子扣减
        Order order = pendingOrder(1L, 100L);
        order.setPayAmount(new BigDecimal("59.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any()))
                .thenReturn(Collections.singletonList(item(1L, 11L, null, 2)));
        when(productMapper.deductStockForOrder(11L, 2)).thenReturn(true);

        assertDoesNotThrow(() -> service.pay(1L, 1));

        verify(productMapper).deductStockForOrder(11L, 2);
        verify(skuMapper, never()).deductStockForOrder(anyLong(), anyInt());
        verify(pointsService).settleEarn(1L, 100L, new BigDecimal("59.00"));
    }

    @Test
    void pay_noSkuItem_stockNotEnough_throws() {
        // H-4 修复验证：商品级原子扣减失败（库存不足）时拒绝支付
        Order order = pendingOrder(1L, 100L);
        order.setPayAmount(new BigDecimal("59.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any()))
                .thenReturn(Collections.singletonList(item(1L, 11L, null, 2)));
        when(productMapper.deductStockForOrder(11L, 2)).thenReturn(false);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.pay(1L, 1));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
    }

    @Test
    void pay_incrementsSalesForNonGiftItems() {
        // 审计修复（P0-3）：支付成功后原子累加商品销量（原实现全链路从未累加 sales）
        Order order = pendingOrder(1L, 100L);
        order.setPayAmount(new BigDecimal("199.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(item(1L, 10L, 2L, 3)));
        when(skuMapper.deductStockForOrder(2L, 3)).thenReturn(true);
        when(productMapper.deductStockUncheckedForOrder(10L, 3)).thenReturn(1);

        service.pay(1L, 1);

        verify(productMapper).incrementSales(10L, 3);
    }

    @Test
    void pay_skipsSalesForGiftItems() {
        // 赠品行（is_gift=1）不计销量
        Order order = pendingOrder(1L, 100L);
        order.setPayAmount(new BigDecimal("59.00"));
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        OrderItem gift = item(1L, 11L, null, 2);
        gift.setIsGift(1);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(gift));
        when(productMapper.deductStockForOrder(11L, 2)).thenReturn(true);

        service.pay(1L, 1);

        verify(productMapper, never()).incrementSales(anyLong(), anyInt());
    }

    @Test
    void pay_orderBelongsToOtherUser_throwsNotFound() {
        // M-15 修复验证：登录用户 100L 不能支付他人（999L）的订单
        when(orderMapper.selectById(1L)).thenReturn(pendingOrder(1L, 999L));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.pay(1L, 1));
        assertEquals(ErrorCode.ORDER_NOT_FOUND.getCode(), ex.getCode());
        verify(orderMapper, never()).update(any(), any());
    }

    // ==================== createOrder（C-1 SKU 绑定校验） ====================

    @Test
    @SuppressWarnings("unchecked")
    void createOrder_skuBelongsToOtherProduct_throwsMismatchBeforeStockDeduct() {
        // C-1 修复验证："商品10 + 商品777的SKU"下单必须在库存预扣减之前被拒绝，
        // 且错误码为 SKU_PRODUCT_MISMATCH（不被库存 try-catch 吞成"库存不足"）
        LoginUserContext.set(100L, 1);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);

        Product product = new Product();
        product.setId(10L);
        product.setShopId(1L);
        product.setStatus(1); // ONLINE
        product.setIsDeleted(0);
        when(productMapper.selectById(10L)).thenReturn(product);

        Sku foreignSku = new Sku();
        foreignSku.setId(5L);
        foreignSku.setProductId(777L); // 归属其他商品
        when(skuMapper.selectById(5L)).thenReturn(foreignSku);

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId("req-c1");
        ProductItemDTO pi = new ProductItemDTO();
        pi.setProductId(10L);
        pi.setSkuId(5L);
        pi.setQuantity(1);
        dto.setProductItems(Collections.singletonList(pi));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.createOrder(dto));
        assertEquals(ErrorCode.SKU_PRODUCT_MISMATCH.getCode(), ex.getCode());
        verify(stockService, never()).deduct(anyLong(), anyInt());
    }

    // ==================== createOrder（审计修复 P1-8 边界） ====================

    @Test
    void createOrder_emptyCartItemIds_throwsParamError() {
        // 审计修复（P1-8）：productItems 与 cartItemIds 均为空时必须显式拒绝，
        // 原实现会把空列表传给 .in(Cart::getId, ...)，拼出 `IN ()` 触发 SQL 语法错误 500
        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId("req-empty-cart");
        dto.setProductItems(null);
        dto.setCartItemIds(Collections.emptyList());

        BusinessException ex = assertThrows(BusinessException.class, () -> service.createOrder(dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(stockService, never()).deduct(anyLong(), anyInt());
        verify(stockService, never()).deductProduct(anyLong(), anyInt());
    }

    @Test
    void createOrder_nullCartItemIds_throwsParamError() {
        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId("req-null-cart");
        dto.setProductItems(null);
        dto.setCartItemIds(null);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.createOrder(dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void createOrder_allGroupsFail_deletesIdempotentKey() {
        // 审计修复（P1-8）：全部分组失败时必须删除 24h 幂等键，否则用户修正后
        // 仍被"订单已提交，请勿重复操作"锁死（Redis 键不随 DB 事务回滚）
        LoginUserContext.set(100L, 1);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);

        com.pzhu.mall.modules.user.mapper.AddressMapper addressMapper =
                mock(com.pzhu.mall.modules.user.mapper.AddressMapper.class);
        inject(service, "addressMapper", addressMapper);

        Product product = new Product();
        product.setId(10L);
        product.setShopId(1L);
        product.setStatus(1); // ONLINE
        product.setIsDeleted(0);
        when(productMapper.selectById(10L)).thenReturn(product);

        com.pzhu.mall.modules.user.entity.Address address = new com.pzhu.mall.modules.user.entity.Address();
        address.setId(5L);
        address.setUserId(100L);
        address.setReceiver("张三");
        address.setPhone("13800000000");
        address.setProvince("四川省");
        address.setCity("成都市");
        address.setDistrict("武侯区");
        address.setDetail("某某路 1 号");
        when(addressMapper.selectById(5L)).thenReturn(address);

        // 库存预扣失败 → 该分组失败 → 全失败分支
        when(stockService.deductProduct(eq(10L), anyInt())).thenReturn(false);

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId("req-all-fail");
        dto.setAddressId(5L);
        ProductItemDTO pi = new ProductItemDTO();
        pi.setProductId(10L);
        pi.setQuantity(1);
        dto.setProductItems(Collections.singletonList(pi));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.createOrder(dto));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
        // 幂等键必须被释放
        verify(stringRedisTemplate).delete(com.pzhu.mall.common.config.RedisKeyPrefix.ORDER
                + ":idempotent:100:req-all-fail");
    }

    // ==================== 第10批 P1：拆单积分标记仅在实际抵扣时置位 ====================

    @Test
    @SuppressWarnings("unchecked")
    void createOrder_pointsNotUsedByFirstShop_keepsPointsAvailableForLaterShop() {
        LoginUserContext.set(100L, 1);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);

        com.pzhu.mall.modules.order.service.OrderGroupProcessor processor =
                mock(com.pzhu.mall.modules.order.service.OrderGroupProcessor.class);
        inject(service, "orderGroupProcessor", processor);

        com.pzhu.mall.modules.user.mapper.AddressMapper addressMapper =
                mock(com.pzhu.mall.modules.user.mapper.AddressMapper.class);
        inject(service, "addressMapper", addressMapper);
        com.pzhu.mall.modules.user.entity.Address address = new com.pzhu.mall.modules.user.entity.Address();
        address.setId(5L);
        address.setUserId(100L);
        address.setReceiver("张三");
        address.setPhone("13800000000");
        address.setProvince("四川省");
        address.setCity("成都市");
        address.setDistrict("武侯区");
        address.setDetail("某某路 1 号");
        when(addressMapper.selectById(5L)).thenReturn(address);

        for (long pid = 10L; pid <= 12L; pid++) {
            Product p = new Product();
            p.setId(pid);
            p.setShopId(pid - 9L); // 三个店铺 1/2/3
            p.setStatus(1);
            p.setIsDeleted(0);
            when(productMapper.selectById(pid)).thenReturn(p);
        }
        when(skuMapper.selectCount(any())).thenReturn(0L);
        when(stockService.deductProduct(anyLong(), anyInt())).thenReturn(true);

        List<Boolean> applyPointsFlags = new java.util.ArrayList<>();
        when(processor.processGroup(any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any()))
                .thenAnswer(inv -> {
                    long shopId = inv.getArgument(1, Long.class);
                    applyPointsFlags.add(inv.getArgument(6, Boolean.class));
                    OrderVO vo = new OrderVO();
                    // 首店无积分可抵扣（0），第二店实际抵扣 5 元，第三店不应再尝试积分
                    vo.setPointsDeductAmount(shopId == 2L ? new BigDecimal("5.00") : BigDecimal.ZERO);
                    return List.of(vo);
                });

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId("req-split-points");
        dto.setAddressId(5L);
        dto.setUsePoints(true);
        List<ProductItemDTO> items = new java.util.ArrayList<>();
        for (long pid = 10L; pid <= 12L; pid++) {
            ProductItemDTO pi = new ProductItemDTO();
            pi.setProductId(pid);
            pi.setQuantity(1);
            items.add(pi);
        }
        dto.setProductItems(items);

        List<OrderVO> orders = service.createOrder(dto);

        assertEquals(3, orders.size());
        assertEquals(List.of(true, true, false), applyPointsFlags);
    }

    // ==================== F-07：库存回滚容错 + 幂等键外层兜底 ====================

    @Test
    @SuppressWarnings("unchecked")
    void createOrder_stockRollbackFails_continuesRollbackAndDeletesKey() {
        // F-07 修复：预扣中途抛异常置 stockFailed 后，某条 rollback 再抛异常不得中断其余回滚，
        // 更不得冒泡为 500 绕过全失败删幂等键（原实现 Redis 抖动即锁死幂等键 24h）
        LoginUserContext.set(100L, 1);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);
        injectAddress();

        for (long pid = 10L; pid <= 12L; pid++) {
            Product p = new Product();
            p.setId(pid);
            p.setShopId(1L);
            p.setStatus(1);
            p.setIsDeleted(0);
            when(productMapper.selectById(pid)).thenReturn(p);
            Sku sku = new Sku();
            sku.setId(pid - 5L); // SKU 5/6/7
            sku.setProductId(pid);
            when(skuMapper.selectById(pid - 5L)).thenReturn(sku);
        }
        when(stockService.deduct(eq(5L), anyInt())).thenReturn(true);
        when(stockService.deduct(eq(6L), anyInt())).thenReturn(true);
        // 第三个 SKU 预扣时 Redis 抖动抛异常 → stockFailed
        when(stockService.deduct(eq(7L), anyInt()))
                .thenThrow(new RuntimeException("redis down"));
        // 回滚走补偿路径（失败落补偿记录）；即便补偿调用本身异常，第二条必须照常回滚
        doThrow(new RuntimeException("redis down"))
                .when(stockService).rollbackWithCompensation(eq(5L), anyInt());

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId("req-f07-rollback");
        dto.setAddressId(5L);
        List<ProductItemDTO> items = new ArrayList<>();
        for (long pid = 10L; pid <= 12L; pid++) {
            ProductItemDTO pi = new ProductItemDTO();
            pi.setProductId(pid);
            pi.setSkuId(pid - 5L);
            pi.setQuantity(1);
            items.add(pi);
        }
        dto.setProductItems(items);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.createOrder(dto));
        // 全失败走正常 STOCK_NOT_ENOUGH 分支，而非回滚异常冒泡的 500
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
        verify(stockService).rollbackWithCompensation(5L, 1);
        verify(stockService).rollbackWithCompensation(6L, 1); // 第一条回滚失败后第二条仍执行
        // 幂等键被释放，允许同 requestId 重试
        verify(stringRedisTemplate).delete(com.pzhu.mall.common.config.RedisKeyPrefix.ORDER
                + ":idempotent:100:req-f07-rollback");
    }

    @Test
    @SuppressWarnings("unchecked")
    void createOrder_unexpectedExceptionAfterKeySet_deletesKeyAndWraps() {
        // F-07 修复：幂等键已写入后出现未预料异常且无成功分组 → 删除幂等键并包装为业务异常，
        // 不再冒泡原始异常且锁死幂等键 24h
        LoginUserContext.set(100L, 1);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);
        injectAddress();

        com.pzhu.mall.modules.order.service.OrderGroupProcessor processor =
                mock(com.pzhu.mall.modules.order.service.OrderGroupProcessor.class);
        inject(service, "orderGroupProcessor", processor);
        // processGroup 返回 null → allOrders.addAll(null) 抛 NPE（分组内 try 之外的未预料异常）
        when(processor.processGroup(any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any()))
                .thenReturn(null);

        Product p = new Product();
        p.setId(10L);
        p.setShopId(1L);
        p.setStatus(1);
        p.setIsDeleted(0);
        when(productMapper.selectById(10L)).thenReturn(p);
        when(skuMapper.selectCount(any())).thenReturn(0L);
        when(stockService.deductProduct(eq(10L), anyInt())).thenReturn(true);

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId("req-f07-outer");
        dto.setAddressId(5L);
        ProductItemDTO pi = new ProductItemDTO();
        pi.setProductId(10L);
        pi.setQuantity(1);
        dto.setProductItems(Collections.singletonList(pi));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.createOrder(dto));
        assertEquals(ErrorCode.SYSTEM_BUSY.getCode(), ex.getCode());
        verify(stringRedisTemplate).delete(com.pzhu.mall.common.config.RedisKeyPrefix.ORDER
                + ":idempotent:100:req-f07-outer");
    }

    @Test
    @SuppressWarnings("unchecked")
    void createOrder_unexpectedExceptionAfterPartialSuccess_returnsSuccessfulOrders() {
        // F-07 修复：已有分组成功落库后出现未预料异常 → 返回已成功订单（部分成功语义），
        // 不吞已落库订单、不删除幂等键（防整单重提造成重复下单）
        LoginUserContext.set(100L, 1);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);
        injectAddress();

        com.pzhu.mall.modules.order.service.OrderGroupProcessor processor =
                mock(com.pzhu.mall.modules.order.service.OrderGroupProcessor.class);
        inject(service, "orderGroupProcessor", processor);
        when(processor.processGroup(any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), any()))
                .thenAnswer(inv -> {
                    long shopId = inv.getArgument(1, Long.class);
                    if (shopId == 1L) {
                        return List.of(new OrderVO());
                    }
                    return null; // 第二店返回 null → addAll NPE
                });

        for (long pid = 10L; pid <= 11L; pid++) {
            Product p = new Product();
            p.setId(pid);
            p.setShopId(pid - 9L);
            p.setStatus(1);
            p.setIsDeleted(0);
            when(productMapper.selectById(pid)).thenReturn(p);
        }
        when(skuMapper.selectCount(any())).thenReturn(0L);
        when(stockService.deductProduct(anyLong(), anyInt())).thenReturn(true);

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setRequestId("req-f07-partial");
        dto.setAddressId(5L);
        List<ProductItemDTO> items = new ArrayList<>();
        for (long pid = 10L; pid <= 11L; pid++) {
            ProductItemDTO pi = new ProductItemDTO();
            pi.setProductId(pid);
            pi.setQuantity(1);
            items.add(pi);
        }
        dto.setProductItems(items);

        List<OrderVO> orders = service.createOrder(dto);

        assertEquals(1, orders.size());
        verify(stringRedisTemplate, never()).delete(anyString());
    }

    /** 注入地址 mock（createOrder 校验收货地址归属）。 */
    private void injectAddress() {
        com.pzhu.mall.modules.user.mapper.AddressMapper addressMapper =
                mock(com.pzhu.mall.modules.user.mapper.AddressMapper.class);
        inject(service, "addressMapper", addressMapper);
        com.pzhu.mall.modules.user.entity.Address address = new com.pzhu.mall.modules.user.entity.Address();
        address.setId(5L);
        address.setUserId(100L);
        address.setReceiver("张三");
        address.setPhone("13800000000");
        address.setProvince("四川省");
        address.setCity("成都市");
        address.setDistrict("武侯区");
        address.setDetail("某某路 1 号");
        when(addressMapper.selectById(5L)).thenReturn(address);
    }

// ==================== review（M-01 赠品拦截 + 评价行为） ====================

    @Test
    void review_giftItem_throwsParamError() {
        // M-01 修复验证：赠品行不可单独评价（后端兜底拦截）
        OrderItem gift = item(50L, 10L, null, 1);
        gift.setIsGift(1);
        when(orderItemMapper.selectById(50L)).thenReturn(gift);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.review(50L, 5, "好评"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(reviewService, never()).submit(any(), any(), any(), any(), any());
    }

    @Test
    void review_itemNotFound_throws() {
        when(orderItemMapper.selectById(999L)).thenReturn(null);

        assertThrows(BusinessException.class, () -> service.review(999L, 5, "x"));
    }

    @Test
    void review_highRating_recordsBehavior() {
        // 好评（>=4）计入评价行为 behaviorType=4
        OrderItem item = item(51L, 10L, null, 1);
        item.setIsGift(0);
        when(orderItemMapper.selectById(51L)).thenReturn(item);

        service.review(51L, 5, "很好");

        verify(reviewService).submit(eq(51L), eq(100L), eq(5), eq("很好"), isNull());
        verify(behaviorService).record(100L, 10L, 4);
    }

    @Test
    void review_lowRating_noBehavior() {
        // 差评（<4）不计入推荐行为矩阵
        OrderItem item = item(52L, 11L, null, 1);
        item.setIsGift(0);
        when(orderItemMapper.selectById(52L)).thenReturn(item);

        service.review(52L, 2, "差评");

        verify(reviewService).submit(eq(52L), eq(100L), eq(2), eq("差评"), isNull());
        verify(behaviorService, never()).record(anyLong(), anyLong(), eq(4));
    }

    // ==================== getDetail（审计修复：批量回填已评价标识） ====================

    @Test
    void getDetail_backfillsReviewedFlag() {
        // 审计回归：订单详情一次性批量回填"已评价"标识，
        // 替代前端按 productId 逐个拉评价列表再匹配 orderItemId 的 N+1 + 分页截断探测
        LoginUserContext.set(100L, 1);
        Order order = new Order();
        order.setId(1L);
        order.setUserId(100L);
        order.setStatus(4);
        order.setIsDeleted(0);
        when(orderMapper.selectById(1L)).thenReturn(order);

        OrderItem reviewed = item(61L, 10L, null, 1);
        reviewed.setIsGift(0);
        OrderItem pending = item(62L, 11L, null, 1);
        pending.setIsGift(0);
        when(orderItemMapper.selectList(any())).thenReturn(Arrays.asList(reviewed, pending));
        when(reviewService.selectReviewedOrderItemIds(any())).thenReturn(java.util.Set.of(61L));

        var vo = service.getDetail(1L);

        assertNotNull(vo);
        assertEquals(2, vo.getItems().size());
        assertTrue(vo.getItems().get(0).getReviewed(), "已评价的订单项必须回填 reviewed=true");
        assertFalse(vo.getItems().get(1).getReviewed(), "未评价的订单项必须回填 reviewed=false");
        // 只查一次（批量 IN 查询），不是逐项查询
        verify(reviewService, times(1)).selectReviewedOrderItemIds(any());
    }

    // ==================== deleteOrder（B-1 删除订单） ====================

    private static Order cancelledOrder(Long id, Long userId) {
        Order order = new Order();
        order.setId(id);
        order.setUserId(userId);
        order.setStatus(5); // 已取消
        order.setIsDeleted(0);
        return order;
    }

    @Test
    void deleteOrder_cancelledStatus_success() {
        // O-01：状态=5 本人删除 → 成功，is_deleted=1
        LoginUserContext.set(100L, 1);
        Order order = cancelledOrder(1L, 100L);
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.deleteOrder(100L, 1L);
        // 原子 UPDATE 携带 is_deleted=1 条件
        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper> captor =
                org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        assertNotNull(captor.getValue());
    }

    @Test
    void deleteOrder_pendingStatus_rejected() {
        // O-02：状态=0（待付款）→ 抛 10001
        LoginUserContext.set(100L, 1);
        Order order = pendingOrder(1L, 100L);
        order.setIsDeleted(0);
        when(orderMapper.selectById(1L)).thenReturn(order);

        com.pzhu.mall.common.exception.BusinessException ex =
                assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                        () -> service.deleteOrder(100L, 1L));
        assertTrue(ex.getMessage().contains("仅已取消或已退款"));
    }

    @Test
    void deleteOrder_otherUserOrder_forbidden() {
        // O-03：他人订单 → 抛 10003（IDOR）
        LoginUserContext.set(100L, 1);
        Order order = cancelledOrder(1L, 200L);
        when(orderMapper.selectById(1L)).thenReturn(order);

        assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                () -> service.deleteOrder(100L, 1L));
    }

    @Test
    void deleteOrder_alreadyDeleted_idempotentSuccess() {
        // #25 N-11：本人已删除订单再次删除幂等成功，且不再执行 UPDATE
        LoginUserContext.set(100L, 1);
        Order order = cancelledOrder(1L, 100L);
        order.setIsDeleted(1);
        when(orderMapper.selectById(1L)).thenReturn(order);

        assertDoesNotThrow(() -> service.deleteOrder(100L, 1L));
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void deleteOrder_concurrentUpdate_rejected() {
        // O-05：并发删除（update 返回 0）→ 抛"状态已变化"
        LoginUserContext.set(100L, 1);
        Order order = cancelledOrder(1L, 100L);
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        com.pzhu.mall.common.exception.BusinessException ex =
                assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                        () -> service.deleteOrder(100L, 1L));
        assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                () -> service.deleteOrder(100L, 1L));
    }

    @Test
    void cancelOrder_alreadyCancelled_idempotentSuccessWithoutStockRollback() {
        // #25 N-11：已取消订单重复取消幂等成功，副作用不再执行
        LoginUserContext.set(100L, 1);
        Order order = pendingOrder(1L, 100L);
        order.setStatus(5);
        when(orderMapper.selectById(1L)).thenReturn(order);

        assertDoesNotThrow(() -> service.cancelOrder(1L));
        verify(orderMapper, never()).update(any(), any());
        verify(stockService, never()).rollbackWithCompensation(anyLong(), anyInt());
    }

    @Test
    void confirmReceive_alreadyCompleted_idempotentSuccessWithoutLogisticsUpdate() {
        // #25 N-11：已完成订单重复确认幂等成功，不再回写物流
        LoginUserContext.set(100L, 1);
        Order order = pendingOrder(1L, 100L);
        order.setStatus(4);
        when(orderMapper.selectById(1L)).thenReturn(order);

        assertDoesNotThrow(() -> service.confirmReceive(1L));
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void ship_sameLogistics_idempotentSuccess() {
        // #25 N-11：同一物流信息重复发货幂等成功，不重复写物流
        Order order = pendingOrder(1L, 100L);
        order.setShopId(8L);
        order.setStatus(2);
        when(orderMapper.selectById(1L)).thenReturn(order);
        com.pzhu.mall.modules.logistics.entity.Logistics existing =
                new com.pzhu.mall.modules.logistics.entity.Logistics();
        existing.setCompany("顺丰");
        existing.setTrackingNo("SF123");
        when(logisticsMapper.selectOne(any())).thenReturn(existing);

        assertDoesNotThrow(() -> service.ship(1L, "顺丰", "SF123", 8L));
        verify(logisticsMapper, never()).insert(any());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    void ship_differentLogistics_conflict() {
        // #25 N-11：已发货但物流信息不一致，继续报状态冲突且不写物流
        Order order = pendingOrder(1L, 100L);
        order.setShopId(8L);
        order.setStatus(2);
        when(orderMapper.selectById(1L)).thenReturn(order);
        com.pzhu.mall.modules.logistics.entity.Logistics existing =
                new com.pzhu.mall.modules.logistics.entity.Logistics();
        existing.setCompany("顺丰");
        existing.setTrackingNo("SF123");
        when(logisticsMapper.selectOne(any())).thenReturn(existing);

        assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                () -> service.ship(1L, "顺丰", "SF999", 8L));
        verify(logisticsMapper, never()).insert(any());
    }

    @Test
    void listByUser_filtersDeletedOrders() {
        // O-06：listByUser 过滤 is_deleted=1（审核修正验证）
        // 审计修复（P1-13）：缺省分页参数不再退化为全量 selectList，统一走 selectPage（默认 20 条）
        LoginUserContext.set(100L, 1);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Order> page =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20);
        page.setRecords(java.util.Collections.emptyList());
        when(orderMapper.selectPage(any(), any())).thenReturn(page);

        service.listByUser();

        verify(orderMapper).selectPage(any(), any());
        verify(orderMapper, never()).selectList(any());
    }

    @Test
    void listByUser_illegalPageSize_fallsBackToDefault() {
        // 审计修复（P1-13）：pageSize<=0 / pageNum<1 必须回退合法默认值（20 / 1），不得全表扫描
        LoginUserContext.set(100L, 1);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Order> page =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20);
        page.setRecords(java.util.Collections.emptyList());
        when(orderMapper.selectPage(any(), any())).thenReturn(page);

        service.listByUser(0, 0, null);

        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.extension.plugins.pagination.Page<Order>> captor =
                org.mockito.ArgumentCaptor.forClass(
                        com.baomidou.mybatisplus.extension.plugins.pagination.Page.class);
        verify(orderMapper).selectPage(captor.capture(), any());
        assertEquals(1L, captor.getValue().getCurrent());
        assertEquals(20L, captor.getValue().getSize());
    }

    @Test
    void listByUser_oversizedPageSize_clampedTo100() {
        // 审计修复（P1-13）：pageSize 超上限钳制为 100
        LoginUserContext.set(100L, 1);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Order> page =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 100);
        page.setRecords(java.util.Collections.emptyList());
        when(orderMapper.selectPage(any(), any())).thenReturn(page);

        service.listByUser(2, 9999, null);

        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.extension.plugins.pagination.Page<Order>> captor =
                org.mockito.ArgumentCaptor.forClass(
                        com.baomidou.mybatisplus.extension.plugins.pagination.Page.class);
        verify(orderMapper).selectPage(captor.capture(), any());
        assertEquals(2L, captor.getValue().getCurrent());
        assertEquals(100L, captor.getValue().getSize());
    }

    // ==================== ship（E-1 补测：发货链路） ====================

    private static Order shippedReadyOrder(Long id, Long shopId) {
        Order order = new Order();
        order.setId(id);
        order.setShopId(shopId);
        order.setStatus(1); // 待发货
        order.setIsDeleted(0);
        return order;
    }

    @Test
    void ship_success_writesLogistics() {
        // SHIP-01：发货成功 → 状态2 + 物流记录
        LoginUserContext.set(100L, 1);
        Order order = shippedReadyOrder(1L, 1L);
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.ship(1L, "顺丰速运", "SF123456", 1L);

        verify(orderMapper).update(isNull(), any());
        verify(logisticsMapper).insert(any());
    }

    @Test
    void ship_otherShop_throwsNotFound() {
        // SHIP-02：非本店订单 → 40005
        Order order = shippedReadyOrder(1L, 99L);
        when(orderMapper.selectById(1L)).thenReturn(order);

        assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                () -> service.ship(1L, "顺丰", "SF123", 1L));
        verify(logisticsMapper, never()).insert(any());
    }

    @Test
    void ship_wrongStatus_throwsStatusInvalid() {
        // SHIP-03：非待发货状态（status=2）→ 40004
        LoginUserContext.set(100L, 1);
        Order order = shippedReadyOrder(1L, 1L);
        order.setStatus(2);
        when(orderMapper.selectById(1L)).thenReturn(order);

        assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                () -> service.ship(1L, "顺丰", "SF123", 1L));
    }

    @Test
    void ship_concurrentUpdate_throwsStatusInvalid() {
        // SHIP-04：并发（update=0）→ 40004
        LoginUserContext.set(100L, 1);
        Order order = shippedReadyOrder(1L, 1L);
        when(orderMapper.selectById(1L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                () -> service.ship(1L, "顺丰", "SF123", 1L));
        verify(logisticsMapper, never()).insert(any());
    }

    // ==================== helpers ====================

    private static Order pendingOrder(Long id, Long userId) {
        Order order = new Order();
        order.setId(id);
        order.setUserId(userId);
        order.setStatus(0);
        return order;
    }

    private static OrderItem item(Long id, Long productId, Long skuId, int quantity) {
        OrderItem item = new OrderItem();
        item.setId(id);
        item.setOrderId(1L);
        item.setProductId(productId);
        item.setSkuId(skuId);
        item.setQuantity(quantity);
        return item;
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
