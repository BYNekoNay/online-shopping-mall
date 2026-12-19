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
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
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
        verify(skuMapper).restoreStock(700L, 2);
        verify(productMapper).restoreStock(900L, 2);
        // Redis：改用 Lua（仅 key 已存在时 INCRBY），不再直接 INCRBY（key 不存在时会污染库存上限）
        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:700")), eq("2"));
        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:product:900")), eq("2"));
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

        verify(productMapper).restoreStock(900L, 3);
        verify(skuMapper, never()).restoreStock(anyLong(), anyInt());
        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:product:900")), eq("3"));
        verify(valueOperations, never()).increment(anyString(), anyLong());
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
        assertEquals(3, captor.getValue().getPrevOrderStatus(), "应快照申请前的订单状态");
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
    void audit_refundNotFound_throws() {
        when(refundMapper.selectById(1L)).thenReturn(null);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, true, "ok", 8L));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void audit_alreadyAudited_throws() {
        when(refundMapper.selectById(1L)).thenReturn(refund(1L, 5L, 1)); // 已通过
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.audit(1L, true, "ok", 8L));
        assertEquals(ErrorCode.ORDER_STATUS_INVALID.getCode(), ex.getCode());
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
        o.setStatus(3);
        return o;
    }

    private static Refund refund(Long id, Long orderId, int status) {
        Refund r = new Refund();
        r.setId(id);
        r.setOrderId(orderId);
        r.setStatus(status);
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
