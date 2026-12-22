package com.pzhu.mall.modules.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.marketing.service.PointsService;
import com.pzhu.mall.modules.order.dto.RefundApplyDTO;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.entity.OrderItem;
import com.pzhu.mall.modules.order.entity.Refund;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.order.mapper.RefundMapper;
import com.pzhu.mall.modules.order.vo.RefundVO;
import com.pzhu.mall.security.LoginUserContext;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * 6.5 RefundService 单元测试。
 * <p>覆盖退款申请（H-01 归属校验防 IDOR、M-04 订单行归属、赠品排除、幂等）、
 * 商家审核（店铺归属、原子状态流转、积分扣回）。</p>
 */
class RefundServiceTest {

    private RefundMapper refundMapper;
    private OrderMapper orderMapper;
    private OrderItemMapper orderItemMapper;
    private PointsService pointsService;
    private StringRedisTemplate stringRedisTemplate;
    private ValueOperations<String, String> valueOperations;
    private com.pzhu.mall.modules.product.mapper.ProductMapper productMapper;
    private com.pzhu.mall.modules.product.mapper.SkuMapper skuMapper;
    private com.pzhu.mall.modules.logistics.mapper.LogisticsMapper logisticsMapper;
    private com.pzhu.mall.modules.order.component.StockService stockService;
    private RefundService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Refund.class);
        TableInfoHelper.initTableInfo(assistant, Order.class);
        TableInfoHelper.initTableInfo(assistant, OrderItem.class);
        // 审计修复（P1-9）：还原订单状态时会用 LambdaQueryWrapper<Logistics> 推导历史退款单的原状态
        TableInfoHelper.initTableInfo(assistant, com.pzhu.mall.modules.logistics.entity.Logistics.class);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        refundMapper = mock(RefundMapper.class);
        orderMapper = mock(OrderMapper.class);
        orderItemMapper = mock(OrderItemMapper.class);
        pointsService = mock(PointsService.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        productMapper = mock(com.pzhu.mall.modules.product.mapper.ProductMapper.class);
        skuMapper = mock(com.pzhu.mall.modules.product.mapper.SkuMapper.class);
        logisticsMapper = mock(com.pzhu.mall.modules.logistics.mapper.LogisticsMapper.class);
        stockService = mock(com.pzhu.mall.modules.order.component.StockService.class);
        // 审计修复（P1-9）：apply() 需把订单原子置为"退款中(6)"，默认放行（单测可覆盖）
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service = new RefundService();
        inject(service, "refundMapper", refundMapper);
        inject(service, "orderMapper", orderMapper);
        inject(service, "orderItemMapper", orderItemMapper);
        inject(service, "pointsService", pointsService);
        inject(service, "stringRedisTemplate", stringRedisTemplate);
        inject(service, "productMapper", productMapper);
        inject(service, "skuMapper", skuMapper);
        inject(service, "logisticsMapper", logisticsMapper);
        inject(service, "stockService", stockService);

        LoginUserContext.set(100L, 1);
    }

    @AfterEach
    void tearDown() {
        LoginUserContext.clear();
    }

    // ==================== apply ====================

    @Test
    void apply_success_createsPendingRefund() {
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));

        RefundApplyDTO dto = applyDto(5L, null, new BigDecimal("200.00"));
        service.apply(dto);

        ArgumentCaptor<Refund> captor = ArgumentCaptor.forClass(Refund.class);
        verify(refundMapper).insert(captor.capture());
        Refund saved = captor.getValue();
        assertEquals(5L, saved.getOrderId());
        assertEquals(0, saved.getStatus()); // 待审核
        assertEquals(new BigDecimal("200.00"), saved.getAmount());
    }

    @Test
    void apply_duplicateRequest_throws() {
        // O-02 修复后语义：幂等键在所有校验通过后才写入，
        // 此处先让校验通过（有效订单），再让 setIfAbsent 返回 false 表示重复提交
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(false);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("200.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_validationFailure_doesNotOccupyIdempotentKey() {
        // O-02 修复验证：校验失败（金额超限）时不得写入幂等键，用户可立即重试
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("200.01"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        // 关键断言：校验失败路径下 setIfAbsent 从未被调用（幂等键未占用）
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString(), anyLong(), any());
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_notOwner_throws() {
        // H-01 修复验证：他人订单不可退款（IDOR 防护）
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 999L, 8L, new BigDecimal("200.00")));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("100.00"))));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_orderNotFound_throws() {
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("100.00"))));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void apply_amountExceedsPayAmount_throws() {
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("200.01"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void apply_amountNotPositive_throws() {
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, BigDecimal.ZERO)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void apply_giftItem_throws() {
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        OrderItem gift = new OrderItem();
        gift.setId(30L);
        gift.setOrderId(5L);
        gift.setIsGift(1);
        when(orderItemMapper.selectById(30L)).thenReturn(gift);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, 30L, new BigDecimal("10.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void apply_itemFromOtherOrder_throws() {
        // M-04 修复验证：订单行必须属于当前订单，防止引用他人订单的行
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        OrderItem foreign = new OrderItem();
        foreign.setId(30L);
        foreign.setOrderId(6L); // 属于另一订单
        when(orderItemMapper.selectById(30L)).thenReturn(foreign);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, 30L, new BigDecimal("10.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void apply_orderUnpaid_throwsStatusInvalid() {
        // H-7 修复验证：待付款(0)订单没有支付事实，不允许申请退款
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        Order unpaid = order(5L, 100L, 8L, new BigDecimal("200.00"));
        unpaid.setStatus(0);
        when(orderMapper.selectById(5L)).thenReturn(unpaid);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("100.00"))));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_orderCancelled_throwsStatusInvalid() {
        // H-7 修复验证：已取消(5)订单退款会造成 5→7 非法状态迁移
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        Order cancelled = order(5L, 100L, 8L, new BigDecimal("200.00"));
        cancelled.setStatus(5);
        when(orderMapper.selectById(5L)).thenReturn(cancelled);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("100.00"))));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_existingPendingRefund_throws() {
        // H-8 修复验证：同订单已有待审核退款记录时拒绝再次申请，防止重复退款/重复扣回积分
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.selectCount(any())).thenReturn(1L);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("100.00"))));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_onlyRejectedRefundExists_allowsReapply() {
        // H-8 边界：已驳回(status=2)的退款记录不阻塞用户重新申请
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);

        service.apply(applyDto(5L, null, new BigDecimal("200.00")));

        verify(refundMapper).insert(any(Refund.class));
    }

    // ==================== audit ====================

    @Test
    void audit_approve_updatesOrderAndClawsBackPoints() {
        Refund refund = refund(1L, 5L, 0);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.emptyList());

        service.audit(1L, true, "同意退款", 8L);

        verify(orderMapper).update(isNull(), any());      // 订单 → 已退款(7)
        verify(pointsService).clawback(5L);               // 积分扣回
        verify(pointsService).refundDeduct(5L);           // H-5：返还下单抵扣积分
    }

    @Test
    void audit_approve_restoresSkuAndProductStock() {
        // 审计修复（P0-2）：SKU 项退款必须"双还"——SKU + 商品主表库存（与支付双扣口径一致），
        // 原实现只还 SKU，商品主表库存永久少算
        Refund refund = refund(1L, 5L, 0);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        OrderItem skuItem = new OrderItem();
        skuItem.setProductId(900L);
        skuItem.setSkuId(700L);
        skuItem.setQuantity(2);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(skuItem));

        service.audit(1L, true, "同意退款", 8L);

        // DB 层：SKU + 商品主表双还
        verify(skuMapper).restoreStockForOrder(700L, 2);
        verify(productMapper).restoreStockForOrder(900L, 2);
        // F-04 修复：Redis 归还走 StockService 补偿路径（带锁归还，失败落补偿记录重试），
        // 不再直连 Lua 且失败仅记 debug
        verify(stockService).rollbackWithCompensation(700L, 2);
        verify(stockService).rollbackProductWithCompensation(900L, 2);
        verify(valueOperations, never()).increment(anyString(), anyLong());
    }

    @Test
    void audit_approve_restoresProductStockForNoSkuItem() {
        // O-01 修复验证：无 SKU 商品退款后归还 product 级库存
        Refund refund = refund(1L, 5L, 0);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        OrderItem noSkuItem = new OrderItem();
        noSkuItem.setProductId(900L);
        noSkuItem.setSkuId(null);
        noSkuItem.setQuantity(3);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(noSkuItem));

        service.audit(1L, true, "同意退款", 8L);

        verify(productMapper).restoreStockForOrder(900L, 3);
        verify(skuMapper, never()).restoreStockForOrder(anyLong(), anyInt());
        verify(stockService).rollbackProductWithCompensation(900L, 3);
        verify(stockService, never()).rollbackWithCompensation(anyLong(), anyInt());
        verify(valueOperations, never()).increment(anyString(), anyLong());
    }

    // ==================== Issue #8：退款口径（仅退款不回补库存/退款扣销量/售后时效） ====================

    @Test
    void audit_approve_onlyRefund_noStockRestore_butDeductsSales() {
        Refund refund = refund(1L, 5L, 0);
        refund.setType(1); // 仅退款：不退货
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        OrderItem item = new OrderItem();
        item.setId(1001L);
        item.setOrderId(5L);
        item.setProductId(900L);
        item.setSkuId(700L);
        item.setQuantity(2);
        item.setIsGift(0);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(item));

        service.audit(1L, true, "同意仅退款", 8L);

        verify(skuMapper, never()).restoreStockForOrder(anyLong(), anyInt());
        verify(productMapper, never()).restoreStockForOrder(anyLong(), anyInt());
        verify(stockService, never()).rollbackWithCompensation(anyLong(), anyInt());
        verify(stockService, never()).rollbackProductWithCompensation(anyLong(), anyInt());
        verify(productMapper).decrementSales(900L, 2);
    }

    @Test
    void audit_approve_returnRefund_restoresStockAndDeductsSales() {
        Refund refund = refund(1L, 5L, 0);
        refund.setType(2); // 退货退款
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        OrderItem item = new OrderItem();
        item.setId(1001L);
        item.setOrderId(5L);
        item.setProductId(900L);
        item.setSkuId(700L);
        item.setQuantity(2);
        item.setIsGift(0);
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(item));

        service.audit(1L, true, "同意退货退款", 8L);

        verify(skuMapper).restoreStockForOrder(700L, 2);
        verify(productMapper).restoreStockForOrder(900L, 2);
        verify(productMapper).decrementSales(900L, 2);
    }

    @Test
    void audit_repeatAudit_doesNotDoubleDeductSales() {
        // #25 N-11：同结论重复审核幂等成功，不重复执行副作用
        Refund refund = refund(1L, 5L, 1); // 已通过
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));

        assertDoesNotThrow(() -> service.audit(1L, true, "重复审核", 8L));

        verify(refundMapper, never()).update(any(), any());
        verify(productMapper, never()).decrementSales(anyLong(), anyInt());
    }

    @Test
    void apply_completedWithin15Days_allowed() {
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        Order o = order(5L, 100L, 8L, new BigDecimal("200.00"));
        o.setStatus(4);
        // #30 #8：售后时效以 complete_time 为准
        o.setCompleteTime(LocalDateTime.now().minusDays(14).plusHours(23));
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.selectCount(any())).thenReturn(0L);

        assertDoesNotThrow(() -> service.apply(applyDto(5L, null, new BigDecimal("200.00"))));
        verify(refundMapper).insert(any(Refund.class));
    }

    @Test
    void apply_completedOver15Days_rejected() {
        Order o = order(5L, 100L, 8L, new BigDecimal("200.00"));
        o.setStatus(4);
        o.setCompleteTime(LocalDateTime.now().minusDays(16));
        when(orderMapper.selectById(5L)).thenReturn(o);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("200.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("15"));
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_completeTimeMissing_throwsParamError() {
        // #30 #8：completeTime/updateTime/createTime 全空时不得跳过时效校验
        Order o = order(5L, 100L, 8L, new BigDecimal("200.00"));
        o.setStatus(4);
        o.setCompleteTime(null);
        o.setUpdateTime(null);
        o.setCreateTime(null);
        when(orderMapper.selectById(5L)).thenReturn(o);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("200.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("完成时间"));
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    // ==================== 审计修复（P0-4）：优惠抵扣订单行级退款 ====================

    @Test
    void apply_lineRefundWithDiscount_allowsUpToMinLineAndPay() {
        // 回归原死锁：行金额 100 > 实付 80（券抵扣 20），原实现要求 amount == 100 且 amount <= 80，
        // 互斥 → 行级退款 100% 失败。现上限 = min(100, 80) = 80
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("80.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);
        when(orderItemMapper.selectById(30L)).thenReturn(lineItem(30L, 5L, new BigDecimal("100.00"), 1));

        assertDoesNotThrow(() -> service.apply(applyDto(5L, 30L, new BigDecimal("80.00"))));

        verify(refundMapper).insert(any(Refund.class));
    }

    @Test
    void apply_lineRefundExceedsLineCap_throws() {
        // 上限 = min(行金额 100, 实付 200) = 100，申请 120 → 拒绝（实付上限校验不会先拦截）
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);
        when(orderItemMapper.selectById(30L)).thenReturn(lineItem(30L, 5L, new BigDecimal("100.00"), 1));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, 30L, new BigDecimal("120.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_lineRefundBelowLineAmount_allowed() {
        // 0 < amount <= 上限 即可（不再强制等于行金额）
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);
        when(orderItemMapper.selectById(30L)).thenReturn(lineItem(30L, 5L, new BigDecimal("100.00"), 1));

        assertDoesNotThrow(() -> service.apply(applyDto(5L, 30L, new BigDecimal("50.00"))));

        verify(refundMapper).insert(any(Refund.class));
    }

    @Test
    void audit_reject_restoresOrderStatus_noClawback() {
        // 审计修复（P1-9）：审核拒绝后必须把订单从"退款中(6)"还原为申请前的状态，
        // 否则订单会永久卡在退款中，用户既看不到原状态也无法再次申请退款
        Refund refund = refund(1L, 5L, 0);
        refund.setPrevOrderStatus(3);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);

        service.audit(1L, false, "不符合退款条件", 8L);

        verify(orderMapper).update(isNull(), any());   // 订单状态还原（WHERE status=6）
        verify(pointsService, never()).clawback(anyLong());
        verify(pointsService, never()).refundDeduct(anyLong());
        verify(stringRedisTemplate).delete(anyString()); // 幂等键释放，允许重新申请
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void audit_reject_restoresSnapshotStatus() {
        // 审计修复（P1-9）：还原值必须取申请时写入的 prev_order_status 快照
        Refund refund = refund(1L, 5L, 0);
        refund.setPrevOrderStatus(2);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);

        service.audit(1L, false, "不符合退款条件", 8L);

        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper> captor =
                org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(2),
                "应还原为申请前的状态 2（已发货）");
        verify(logisticsMapper, never()).selectCount(any());
    }

    @Test
    void audit_reject_legacyRefundShipped_derivesShippedStatus() {
        // 审计修复（P1-9）：历史退款单（prev_order_status 为 NULL）按物流记录推导，
        // 已有物流记录 → 还原为 2（已发货）
        Refund refund = refund(1L, 5L, 0);
        refund.setPrevOrderStatus(null);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(logisticsMapper.selectCount(any())).thenReturn(1L);

        service.audit(1L, false, "不符合退款条件", 8L);

        verify(logisticsMapper).selectCount(any());
        verify(orderMapper).update(isNull(), any());
    }

    @Test
    void audit_reject_legacyRefundNotShipped_derivesPendingStatus() {
        // 审计修复（P1-9）：无物流记录 → 还原为 1（待发货）
        Refund refund = refund(1L, 5L, 0);
        refund.setPrevOrderStatus(null);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(logisticsMapper.selectCount(any())).thenReturn(0L);

        service.audit(1L, false, "不符合退款条件", 8L);

        verify(logisticsMapper).selectCount(any());
        verify(orderMapper).update(isNull(), any());
    }

    @Test
    void apply_setsOrderToRefunding_andSnapshotsPrevStatus() {
        // 审计修复（P1-9）：申请退款即把订单置为"退款中(6)"，并快照申请前状态
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));

        service.apply(applyDto(5L, null, new BigDecimal("200.00")));

        ArgumentCaptor<Refund> captor = ArgumentCaptor.forClass(Refund.class);
        verify(refundMapper).insert(captor.capture());
        assertEquals(4, captor.getValue().getPrevOrderStatus(), "应快照申请前的订单状态");
        verify(orderMapper).update(isNull(), any()); // 订单 → 退款中(6)
    }

    @Test
    void apply_orderStatusChangedConcurrently_throwsAndReleasesKey() {
        // 审计修复（P1-9）：原子更新订单状态未命中（并发下订单状态已变）时拒绝并释放幂等键
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("200.00"))));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(stringRedisTemplate).delete(anyString()); // 幂等键释放，允许重试
    }

    @Test
    void audit_approve_wholeOrderOrderUpdateMissed_throwsAndRollsBack() {
        // #25 S-7：整单退款写回订单 status=7 未命中时必须抛异常回滚，不能按成功提交
        Refund refund = refund(1L, 5L, 0);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, true, "同意退款", 8L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(pointsService, never()).clawback(anyLong());
        verify(pointsService, never()).refundDeduct(anyLong());
    }

    @Test
    void audit_reject_orderRestoreMissed_throwsAndRollsBack() {
        // #25 S-7：审核拒绝还原订单状态未命中时抛异常回滚
        Refund refund = refund(1L, 5L, 0);
        refund.setPrevOrderStatus(2);
        when(refundMapper.selectById(1L)).thenReturn(refund);
        Order o = order(5L, 100L, 8L, new BigDecimal("200.00"));
        o.setStatus(6);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, false, "拒绝退款", 8L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(pointsService, never()).clawback(anyLong());
    }

    @Test
    void audit_approve_lineRefundRestoreMissed_throwsAndRollsBack() {
        // #25 S-7：部分退款还原原状态未命中时抛异常回滚
        Refund refund = refund(1L, 5L, 0);
        refund.setOrderItemId(1001L);
        refund.setPrevOrderStatus(3);
        refund.setAmount(new BigDecimal("50.00"));
        when(refundMapper.selectById(1L)).thenReturn(refund);
        Order o = order(5L, 100L, 8L, new BigDecimal("200.00"));
        o.setStatus(6);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(0);
        when(refundMapper.selectList(any())).thenReturn(Collections.singletonList(refund));
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(
                lineItem(1001L, 5L, new BigDecimal("50.00"), 1)));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, true, "同意部分退款", 8L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(pointsService, never()).clawbackForRefund(anyLong(), any(), anyBoolean());
        verify(stockService, never()).rollbackWithCompensation(anyLong(), anyInt());
    }

    @Test
    void audit_refundNotFound_throws() {
        when(refundMapper.selectById(1L)).thenReturn(null);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, true, "ok", 8L));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void audit_alreadyAudited_idempotentSuccess() {
        when(refundMapper.selectById(1L)).thenReturn(refund(1L, 5L, 1)); // 已通过
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        assertDoesNotThrow(() -> service.audit(1L, true, "ok", 8L));
        verify(refundMapper, never()).update(any(), any());
    }

    @Test
    void audit_oppositeDecision_throwsConflict() {
        // #25 N-11：已通过后改驳回，属于相反目标，必须报错且不执行任何副作用
        when(refundMapper.selectById(1L)).thenReturn(refund(1L, 5L, 1));
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, false, "ok", 8L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(refundMapper, never()).update(any(), any());
    }

    @Test
    void audit_alreadyAudited_otherShopStillNotFound() {
        // #25 N-11：幂等成功必须在校验店铺归属之后，越权店铺仍返回 NOT_FOUND
        when(refundMapper.selectById(1L)).thenReturn(refund(1L, 5L, 1));
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 9L, new BigDecimal("200.00")));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, true, "ok", 8L));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void audit_shopNotOwner_throws() {
        when(refundMapper.selectById(1L)).thenReturn(refund(1L, 5L, 0));
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 9L, new BigDecimal("200.00"))); // 店铺 9 ≠ 8

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, true, "ok", 8L));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
        verify(refundMapper, never()).update(any(), any());
    }

    @Test
    void audit_concurrentAuditLost_throws() {
        // M7 修复验证：WHERE status=0 影响 0 行 → 已被并发审核 → 不再扣积分
        when(refundMapper.selectById(1L)).thenReturn(refund(1L, 5L, 0));
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, true, "ok", 8L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
        verify(pointsService, never()).clawback(anyLong());
    }

    // ==================== 第6批 P0-4：行级退款状态与积分分摊 ====================

    @Test
    void audit_approve_lineRefundPartial_restoresPrevStatusAndProratesPoints() {
        Refund refund = refund(1L, 5L, 0);
        refund.setOrderItemId(1001L);
        refund.setPrevOrderStatus(3);
        refund.setAmount(new BigDecimal("50.00"));
        when(refundMapper.selectById(1L)).thenReturn(refund);
        Order o = order(5L, 100L, 8L, new BigDecimal("200.00"));
        o.setStatus(6);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        // computeRefundRatio / isOrderFullyRefunded 均查 status=1 的退款列表：当前仅该行 50/200=0.25
        when(refundMapper.selectList(any())).thenReturn(Collections.singletonList(refund));
        when(orderItemMapper.selectList(any())).thenReturn(java.util.Arrays.asList(
                lineItem(1001L, 5L, new BigDecimal("50.00"), 1),
                lineItem(1002L, 5L, new BigDecimal("50.00"), 1)));

        service.audit(1L, true, "同意部分退款", 8L);

        // 仅退一行 → 不置 status=7，还原为 prevOrderStatus=3
        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper> orderUpdate =
                org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(orderMapper).update(isNull(), orderUpdate.capture());
        assertTrue(orderUpdate.getValue().getParamNameValuePairs().containsValue(3),
                "部分行级退款应还原为申请前状态 3");
        verify(orderMapper, never()).update(isNull(), argThat(w ->
                w instanceof com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper
                        && ((com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<?>) w)
                        .getParamNameValuePairs().containsValue(7)));
        // 积分按累计退款占比 0.25 分摊，而非整单全额
        verify(pointsService).clawbackForRefund(eq(5L),
                argThat(r -> r.compareTo(new BigDecimal("0.250000")) == 0), eq(false));
        verify(pointsService).refundDeductForRefund(eq(5L),
                argThat(r -> r.compareTo(new BigDecimal("0.250000")) == 0), eq(false));
        verify(pointsService, never()).clawback(anyLong());
        verify(pointsService, never()).refundDeduct(anyLong());
    }

    @Test
    void audit_approve_lineRefundAllLinesDone_setsRefundedAndFinalSettlesPoints() {
        Refund refund = refund(1L, 5L, 0);
        refund.setOrderItemId(1001L);
        refund.setPrevOrderStatus(2);
        refund.setAmount(new BigDecimal("200.00"));
        when(refundMapper.selectById(1L)).thenReturn(refund);
        Order o = order(5L, 100L, 8L, new BigDecimal("200.00"));
        o.setStatus(6);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(refundMapper.selectList(any())).thenReturn(Collections.singletonList(refund));
        when(orderItemMapper.selectList(any())).thenReturn(Collections.singletonList(
                lineItem(1001L, 5L, new BigDecimal("200.00"), 1)));

        service.audit(1L, true, "同意退款", 8L);

        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper> orderUpdate =
                org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(orderMapper).update(isNull(), orderUpdate.capture());
        assertTrue(orderUpdate.getValue().getParamNameValuePairs().containsValue(7),
                "全部非赠品行均已退完应置 status=7");
        verify(pointsService).clawbackForRefund(5L, BigDecimal.ONE, true);
        verify(pointsService).refundDeductForRefund(5L, BigDecimal.ONE, true);
        verify(pointsService, never()).clawback(anyLong());
    }

    // ==================== listByUser ====================

    @Test
    void listByUser_returnsOwnRefundsOnly() {
        // 第6批 P1-5：改走自定义 SQL（含买家软删订单），不再依赖 orderMapper.selectList
        when(orderMapper.selectOrderIdsByUserIdIncludeDeleted(any())).thenReturn(Collections.singletonList(5L));
        when(refundMapper.selectList(any())).thenReturn(Collections.singletonList(refund(1L, 5L, 0)));

        List<RefundVO> vos = service.listByUser();
        assertEquals(1, vos.size());
        assertEquals(5L, vos.get(0).getOrderId());
    }

    @Test
    void listByUser_noOrders_returnsEmpty() {
        when(orderMapper.selectOrderIdsByUserIdIncludeDeleted(any())).thenReturn(Collections.emptyList());
        assertTrue(service.listByUser().isEmpty());
        verify(refundMapper, never()).selectList(any());
    }

    // ==================== 第10批 P0：累计退款上限 ====================

    @Test
    void apply_cumulativeApprovedRefund_exceedsRemaining_throws() {
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        OrderItem item = lineItem(30L, 5L, new BigDecimal("100.00"), 1);
        when(orderItemMapper.selectById(30L)).thenReturn(item);
        // 已同意退款 120，剩余可退 80；本行商品金额 100，但最多只能退 80
        Refund approved = refund(90L, 5L, 1);
        approved.setAmount(new BigDecimal("120.00"));
        when(refundMapper.selectList(any())).thenReturn(List.of(approved));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, 30L, new BigDecimal("80.01"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("剩余可退金额"));
        verify(refundMapper, never()).insert(any(Refund.class));
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString(), anyLong(), any());
    }

    @Test
    void apply_cumulativeApprovedRefund_withinRemaining_succeeds() {
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        OrderItem item = lineItem(30L, 5L, new BigDecimal("100.00"), 1);
        when(orderItemMapper.selectById(30L)).thenReturn(item);
        Refund approved = refund(90L, 5L, 1);
        approved.setAmount(new BigDecimal("120.00"));
        when(refundMapper.selectList(any())).thenReturn(List.of(approved));
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);

        service.apply(applyDto(5L, 30L, new BigDecimal("80.00")));

        ArgumentCaptor<Refund> captor = ArgumentCaptor.forClass(Refund.class);
        verify(refundMapper).insert(captor.capture());
        assertEquals(new BigDecimal("80.00"), captor.getValue().getAmount());
    }

    @Test
    void apply_fullyRefunded_throwsNoRefundableAmount() {
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        Refund approved = refund(90L, 5L, 1);
        approved.setAmount(new BigDecimal("200.00"));
        when(refundMapper.selectList(any())).thenReturn(List.of(approved));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, 30L, new BigDecimal("1.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("无可退金额"));
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    // ==================== F-05：行级退款按实付分摊 ====================

    @Test
    void apply_lineRefundCap_allocatedByPaidShare_rejectsAboveShare() {
        // F-05 触发场景：A 60 + B 40、券减 50、实付 50。旧口径 A 行可退 50（min(60,50)）拿回全款白得 B；
        // 分摊口径 A 上限 = 60×50/100 = 30，申请 50 必须拒绝
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        Order o = order(5L, 100L, 8L, new BigDecimal("50.00"));
        o.setTotalAmount(new BigDecimal("100.00"));
        o.setFreightAmount(BigDecimal.ZERO);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.selectCount(any())).thenReturn(0L);
        when(refundMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(orderItemMapper.selectById(30L)).thenReturn(lineItem(30L, 5L, new BigDecimal("60.00"), 1));
        when(orderItemMapper.selectList(any())).thenReturn(List.of(
                lineItem(30L, 5L, new BigDecimal("60.00"), 1),
                lineItem(31L, 5L, new BigDecimal("40.00"), 1)));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, 30L, new BigDecimal("50.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("30.00"), "应提示分摊上限 30.00，实际: " + ex.getMessage());
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_lineRefundCap_atAllocatedShare_succeeds() {
        // 分摊上限内申请（A 退 30）正常通过
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        Order o = order(5L, 100L, 8L, new BigDecimal("50.00"));
        o.setTotalAmount(new BigDecimal("100.00"));
        o.setFreightAmount(BigDecimal.ZERO);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.selectCount(any())).thenReturn(0L);
        when(refundMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(orderItemMapper.selectById(30L)).thenReturn(lineItem(30L, 5L, new BigDecimal("60.00"), 1));
        when(orderItemMapper.selectList(any())).thenReturn(List.of(
                lineItem(30L, 5L, new BigDecimal("60.00"), 1),
                lineItem(31L, 5L, new BigDecimal("40.00"), 1)));

        service.apply(applyDto(5L, 30L, new BigDecimal("30.00")));

        ArgumentCaptor<Refund> captor = ArgumentCaptor.forClass(Refund.class);
        verify(refundMapper).insert(captor.capture());
        assertEquals(new BigDecimal("30.00"), captor.getValue().getAmount());
    }

    @Test
    void apply_lineRefundCap_lastLineAbsorbsTailDifference() {
        // 尾差处理：两行各 50、实付 33.33。首行分摊 50×33.33/100=16.665 向下取整 16.66；
        // 首行退完后末行上限 = 剩余可退 16.67（吸收尾差），两行上限之和恰为实付 33.33
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        Order o = order(5L, 100L, 8L, new BigDecimal("33.33"));
        o.setTotalAmount(new BigDecimal("100.00"));
        o.setFreightAmount(BigDecimal.ZERO);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.selectCount(any())).thenReturn(0L);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(
                lineItem(30L, 5L, new BigDecimal("50.00"), 1),
                lineItem(31L, 5L, new BigDecimal("50.00"), 1)));
        when(orderItemMapper.selectById(30L)).thenReturn(lineItem(30L, 5L, new BigDecimal("50.00"), 1));
        when(orderItemMapper.selectById(31L)).thenReturn(lineItem(31L, 5L, new BigDecimal("50.00"), 1));

        // 首行申请 16.67 超过向下取整后的分摊上限 16.66 → 拒绝
        when(refundMapper.selectList(any())).thenReturn(Collections.emptyList());
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, 30L, new BigDecimal("16.67"))));
        assertTrue(ex.getMessage().contains("16.66"), "应提示分摊上限 16.66，实际: " + ex.getMessage());

        // 首行已退 16.66 后，末行可退满剩余 16.67（公式分摊只给 16.66，尾差由末行吸收）
        Refund approvedFirst = refund(90L, 5L, 1);
        approvedFirst.setOrderItemId(30L);
        approvedFirst.setAmount(new BigDecimal("16.66"));
        when(refundMapper.selectList(any())).thenReturn(List.of(approvedFirst));

        assertDoesNotThrow(() -> service.apply(applyDto(5L, 31L, new BigDecimal("16.67"))));
        verify(refundMapper).insert(any(Refund.class));
    }

    @Test
    void audit_approve_cumulativeEqualsPayButLineUnrefunded_notFullyRefunded() {
        // F-05 修复：累计退款金额达实付不再单独判定"全部退完"——仍有未退行时订单不得置已退款(7)
        // （历史未分摊数据：一行退满 200=实付，另一行未退，旧口径会误判结清致未退行库存永不回补）
        Refund refund = refund(1L, 5L, 0);
        refund.setOrderItemId(1001L);
        refund.setPrevOrderStatus(3);
        refund.setAmount(new BigDecimal("200.00"));
        when(refundMapper.selectById(1L)).thenReturn(refund);
        Order o = order(5L, 100L, 8L, new BigDecimal("200.00"));
        o.setStatus(6);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(refundMapper.selectList(any())).thenReturn(Collections.singletonList(refund));
        when(orderItemMapper.selectList(any())).thenReturn(List.of(
                lineItem(1001L, 5L, new BigDecimal("100.00"), 1),
                lineItem(1002L, 5L, new BigDecimal("100.00"), 1)));

        service.audit(1L, true, "同意退款", 8L);

        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper> orderUpdate =
                org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(orderMapper).update(isNull(), orderUpdate.capture());
        assertTrue(orderUpdate.getValue().getParamNameValuePairs().containsValue(3),
                "仍有未退行时应还原申请前状态 3，而非置已退款 7");
        verify(pointsService).clawbackForRefund(eq(5L),
                argThat(r -> r.compareTo(new BigDecimal("1.000000")) == 0), eq(false));
    }

    // ==================== F-12：部分退款后整单退剩余 ====================

    @Test
    void apply_wholeOrderAfterPartialRefund_amountEqualsRemaining_succeeds() {
        // 已退 A 行 30（实付 50），整单退剩余 20 应可申请（旧口径要求等于实付 50 恒失败）
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("50.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);
        Refund approved = refund(90L, 5L, 1);
        approved.setOrderItemId(30L);
        approved.setAmount(new BigDecimal("30.00"));
        when(refundMapper.selectList(any())).thenReturn(List.of(approved));

        service.apply(applyDto(5L, null, new BigDecimal("20.00")));

        ArgumentCaptor<Refund> captor = ArgumentCaptor.forClass(Refund.class);
        verify(refundMapper).insert(captor.capture());
        assertEquals(new BigDecimal("20.00"), captor.getValue().getAmount());
        assertNull(captor.getValue().getOrderItemId());
    }

    @Test
    void apply_wholeOrderAfterPartialRefund_amountNotRemaining_throws() {
        // 整单金额必须等于剩余可退：退 10（剩余 20）仍属"部分金额整单结清"，拒绝
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("50.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);
        Refund approved = refund(90L, 5L, 1);
        approved.setOrderItemId(30L);
        approved.setAmount(new BigDecimal("30.00"));
        when(refundMapper.selectList(any())).thenReturn(List.of(approved));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("10.00"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("剩余可退金额"));
        verify(refundMapper, never()).insert(any(Refund.class));
    }

    @Test
    void apply_wholeOrderDuplicateGuard_onlyBlocksPendingOrApprovedWholeOrder() {
        // F-12 修复：整单查重条件应为"任一待审核 OR 已通过的整单退款"，
        // 已通过的行级退款不再阻塞整单入口（捕获查询条件验证结构）
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);

        service.apply(applyDto(5L, null, new BigDecimal("200.00")));

        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper> captor =
                org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
        verify(refundMapper).selectCount(captor.capture());
        String sqlSegment = captor.getValue().getSqlSegment();
        assertTrue(sqlSegment.contains("order_item_id IS NULL"),
                "整单查重应包含 order_item_id IS NULL 条件，实际: " + sqlSegment);
    }

    @Test
    void audit_approve_wholeOrderAfterPartial_excludesRefundedLineAndTopsUpPoints() {
        // F-12 修复：整单退剩余审核通过时，库存回补排除已退行（防二次回补虚增），
        // 积分走累计目标补齐（clawback 的订单级幂等守卫会因 type=3 已存在而整笔跳过）
        Refund whole = refund(1L, 5L, 0);
        whole.setAmount(new BigDecimal("20.00"));
        when(refundMapper.selectById(1L)).thenReturn(whole);
        Order o = order(5L, 100L, 8L, new BigDecimal("50.00"));
        o.setStatus(6);
        when(orderMapper.selectById(5L)).thenReturn(o);
        when(refundMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        Refund priorLine = refund(90L, 5L, 1);
        priorLine.setOrderItemId(1001L);
        priorLine.setAmount(new BigDecimal("30.00"));
        when(refundMapper.selectList(any())).thenReturn(List.of(priorLine, whole));

        OrderItem refundedLine = lineItem(1001L, 5L, new BigDecimal("60.00"), 1);
        refundedLine.setProductId(900L);
        OrderItem remainingLine = lineItem(1002L, 5L, new BigDecimal("40.00"), 2);
        remainingLine.setProductId(901L);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(refundedLine, remainingLine));

        service.audit(1L, true, "同意整单退剩余", 8L);

        // 已退行 1001 不再回补，仅回补未退行 1002
        verify(productMapper).restoreStockForOrder(901L, 2);
        verify(productMapper, never()).restoreStockForOrder(eq(900L), anyInt());
        // 积分补齐到全额目标，而非被幂等守卫跳过的 clawback
        verify(pointsService).clawbackForRefund(5L, BigDecimal.ONE, true);
        verify(pointsService).refundDeductForRefund(5L, BigDecimal.ONE, true);
        verify(pointsService, never()).clawback(anyLong());
        verify(pointsService, never()).refundDeduct(anyLong());
    }

    // ==================== L-06：退款金额精度 ====================

    @Test
    void apply_amountScaleExceedsTwoDecimals_throws() {
        // 10.999 落库会被 DECIMAL(10,2) 舍入为 11.00 致账实不符 → 入口直接拒绝
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("200.00")));
        when(refundMapper.selectCount(any())).thenReturn(0L);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.apply(applyDto(5L, null, new BigDecimal("10.999"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("2位小数"));
        verify(refundMapper, never()).insert(any(Refund.class));
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString(), anyLong(), any());
    }

    @Test
    void apply_amountTrailingZero_normalizedToTwoDecimals() {
        // 10.990 实质为 2 位精度：归一化为 10.99 后通过并按归一化金额落库
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any())).thenReturn(true);
        when(orderMapper.selectById(5L)).thenReturn(order(5L, 100L, 8L, new BigDecimal("10.99")));
        when(refundMapper.selectCount(any())).thenReturn(0L);

        service.apply(applyDto(5L, null, new BigDecimal("10.990")));

        ArgumentCaptor<Refund> captor = ArgumentCaptor.forClass(Refund.class);
        verify(refundMapper).insert(captor.capture());
        assertEquals(new BigDecimal("10.99"), captor.getValue().getAmount());
        assertEquals(2, captor.getValue().getAmount().scale());
    }

    // ==================== helpers ====================

    private static RefundApplyDTO applyDto(Long orderId, Long orderItemId, BigDecimal amount) {
        RefundApplyDTO dto = new RefundApplyDTO();
        dto.setOrderId(orderId);
        dto.setOrderItemId(orderItemId);
        dto.setType(1);
        dto.setReason("不想要了");
        dto.setAmount(amount);
        return dto;
    }

    private static Order order(Long id, Long userId, Long shopId, BigDecimal payAmount) {
        Order o = new Order();
        o.setId(id);
        o.setUserId(userId);
        o.setShopId(shopId);
        o.setPayAmount(payAmount);
        o.setStatus(4);
        // #30 #8：已完成订单的售后时效默认按 complete_time 起算，测试基线设为 1 天前
        o.setCompleteTime(LocalDateTime.now().minusDays(1));
        return o;
    }

    private static Refund refund(Long id, Long orderId, int status) {
        Refund r = new Refund();
        r.setId(id);
        r.setOrderId(orderId);
        r.setStatus(status);
        r.setType(2); // 默认退货退款（需回补库存）；仅退款专项用例显式改为 1
        r.setAmount(new BigDecimal("100.00"));
        return r;
    }

    private static OrderItem lineItem(Long id, Long orderId, BigDecimal price, int quantity) {
        OrderItem item = new OrderItem();
        item.setId(id);
        item.setOrderId(orderId);
        item.setIsGift(0);
        item.setPrice(price);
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
