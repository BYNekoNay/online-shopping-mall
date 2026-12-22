package com.pzhu.mall.modules.marketing.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.marketing.entity.Coupon;
import com.pzhu.mall.modules.marketing.entity.UserCoupon;
import com.pzhu.mall.modules.marketing.mapper.CouponMapper;
import com.pzhu.mall.modules.marketing.mapper.UserCouponMapper;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * 6.4 CouponService 单元测试。
 * <p>覆盖满减折扣计算、领取防超发（乐观更新）、核销归属校验与并发重复核销（H-08）、
 * 订单取消释放。</p>
 */
class CouponServiceTest {

    private CouponMapper couponMapper;
    private UserCouponMapper userCouponMapper;
    private UserMapper userMapper;
    private OrderMapper orderMapper;
    private CouponService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Coupon.class);
        TableInfoHelper.initTableInfo(assistant, UserCoupon.class);
    }

    @BeforeEach
    void setUp() {
        couponMapper = mock(CouponMapper.class);
        userCouponMapper = mock(UserCouponMapper.class);
        userMapper = mock(UserMapper.class);
        orderMapper = mock(OrderMapper.class);
        service = new CouponService();
        inject(service, "couponMapper", couponMapper);
        inject(service, "userCouponMapper", userCouponMapper);
        inject(service, "userMapper", userMapper);
        inject(service, "orderMapper", orderMapper);
    }

    // ==================== calculateDiscount ====================

    @Test
    void calculateDiscount_meetsThreshold_returnsDiscount() {
        when(couponMapper.selectById(1L)).thenReturn(coupon("{\"threshold\":100,\"discount\":20}"));
        assertEquals(new BigDecimal("20.00"), service.calculateDiscount(1L, new BigDecimal("150")));
        // 恰好等于门槛也可用
        assertEquals(new BigDecimal("20.00"), service.calculateDiscount(1L, new BigDecimal("100")));
    }

    @Test
    void calculateDiscount_belowThreshold_returnsZero() {
        when(couponMapper.selectById(1L)).thenReturn(coupon("{\"threshold\":100,\"discount\":20}"));
        assertEquals(BigDecimal.ZERO, service.calculateDiscount(1L, new BigDecimal("99.99")));
    }

    @Test
    void calculateDiscount_expired_returnsZero() {
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setValidTo(LocalDateTime.now().minusDays(1));
        when(couponMapper.selectById(1L)).thenReturn(c);
        assertEquals(BigDecimal.ZERO, service.calculateDiscount(1L, new BigDecimal("150")));
    }

    @Test
    void calculateDiscount_invalidJson_returnsZero() {
        when(couponMapper.selectById(1L)).thenReturn(coupon("not-a-json"));
        assertEquals(BigDecimal.ZERO, service.calculateDiscount(1L, new BigDecimal("150")));
    }

    @Test
    void calculateDiscount_stringRule_noDbAccess() {
        assertEquals(new BigDecimal("30.00"),
                service.calculateDiscount("{\"threshold\":200,\"discount\":30}", new BigDecimal("250")));
        assertEquals(BigDecimal.ZERO,
                service.calculateDiscount("{\"threshold\":200,\"discount\":30}", new BigDecimal("100")));
        assertEquals(BigDecimal.ZERO, service.calculateDiscount((String) null, new BigDecimal("100")));
    }

    @Test
    void calculateDiscount_rateRule_returnsPercentageOff() {
        // M-09 修复验证：折扣率规则 rate=0.8（八折），满 100 可用，150 × (1-0.8) = 30.00
        when(couponMapper.selectById(1L)).thenReturn(coupon("{\"threshold\":100,\"rate\":0.8}"));
        assertEquals(new BigDecimal("30.00"), service.calculateDiscount(1L, new BigDecimal("150")));
        // 低于门槛不可用
        assertEquals(BigDecimal.ZERO, service.calculateDiscount(1L, new BigDecimal("99")));
    }

    @Test
    void calculateDiscount_rateRuleInvalid_returnsZero() {
        // M-09 修复验证：rate 超出 (0,1) 视为非法规则
        when(couponMapper.selectById(1L)).thenReturn(coupon("{\"threshold\":100,\"rate\":1.5}"));
        assertEquals(BigDecimal.ZERO, service.calculateDiscount(1L, new BigDecimal("150")));
    }

    // ==================== markUsed (H-08) ====================

    @Test
    void markUsed_success() {
        UserCoupon uc = userCoupon(7L, 100L);
        when(userCouponMapper.selectById(7L)).thenReturn(uc);
        when(userCouponMapper.update(any(UserCoupon.class), any())).thenReturn(1);

        assertDoesNotThrow(() -> service.markUsed(7L, 55L, 100L));

        ArgumentCaptor<UserCoupon> captor = ArgumentCaptor.forClass(UserCoupon.class);
        verify(userCouponMapper).update(captor.capture(), any());
        assertEquals(1, captor.getValue().getStatus());
        assertEquals(55L, captor.getValue().getRelatedOrderId());
        assertNotNull(captor.getValue().getUseTime());
    }

    @Test
    void markUsed_notOwner_throws() {
        // H-08：他人优惠券不得核销
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 999L));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.markUsed(7L, 55L, 100L));
        assertEquals(ErrorCode.COUPON_UNAVAILABLE.getCode(), ex.getCode());
        verify(userCouponMapper, never()).update(any(UserCoupon.class), any());
    }

    @Test
    void markUsed_notFound_throws() {
        when(userCouponMapper.selectById(7L)).thenReturn(null);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.markUsed(7L, 55L, 100L));
        assertEquals(ErrorCode.COUPON_UNAVAILABLE.getCode(), ex.getCode());
    }

    @Test
    void markUsed_concurrentDoubleUse_throws() {
        // H-08 修复验证：WHERE status=0 影响行数为 0 → 已被并发核销 → 抛异常回滚订单事务
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 100L));
        when(userCouponMapper.update(any(UserCoupon.class), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.markUsed(7L, 55L, 100L));
        assertEquals(ErrorCode.COUPON_UNAVAILABLE.getCode(), ex.getCode());
    }

    // ==================== receive ====================

    @Test
    void receive_success_returnsUserCouponId() {
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setStock(10);
        c.setReceivedCount(3);
        when(couponMapper.selectById(1L)).thenReturn(c);
        when(couponMapper.update(isNull(), any())).thenReturn(1);
        when(userCouponMapper.insert(any(UserCoupon.class))).thenAnswer(inv -> {
            inv.getArgument(0, UserCoupon.class).setId(123L);
            return 1;
        });

        Long id = service.receive(100L, 1L);

        assertEquals(123L, id);
        ArgumentCaptor<UserCoupon> captor = ArgumentCaptor.forClass(UserCoupon.class);
        verify(userCouponMapper).insert(captor.capture());
        assertEquals(100L, captor.getValue().getUserId());
        assertEquals(0, captor.getValue().getStatus());
    }

    @Test
    void receive_soldOut_throws() {
        Coupon c = coupon("{}");
        c.setStock(10);
        c.setReceivedCount(10);
        when(couponMapper.selectById(1L)).thenReturn(c);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.receive(100L, 1L));
        assertEquals(ErrorCode.COUPON_SOLD_OUT.getCode(), ex.getCode());
    }

    @Test
    void receive_expired_throws() {
        Coupon c = coupon("{}");
        c.setStock(10);
        c.setReceivedCount(0);
        c.setValidTo(LocalDateTime.now().minusDays(1));
        when(couponMapper.selectById(1L)).thenReturn(c);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.receive(100L, 1L));
        assertEquals(ErrorCode.COUPON_EXPIRED.getCode(), ex.getCode());
    }

    @Test
    void receive_notStarted_throws() {
        // M-08 修复验证：validFrom 在未来 → 领取尚未开始
        Coupon c = coupon("{}");
        c.setStock(10);
        c.setReceivedCount(0);
        c.setValidFrom(LocalDateTime.now().plusDays(1));
        when(couponMapper.selectById(1L)).thenReturn(c);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.receive(100L, 1L));
        assertEquals(ErrorCode.COUPON_NOT_STARTED.getCode(), ex.getCode());
    }

    @Test
    void receive_optimisticLockLost_throws() {
        // 并发领取时乐观更新（received_count CAS）影响 0 行 → 视为抢光
        Coupon c = coupon("{}");
        c.setStock(10);
        c.setReceivedCount(9);
        when(couponMapper.selectById(1L)).thenReturn(c);
        when(couponMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.receive(100L, 1L));
        assertEquals(ErrorCode.COUPON_SOLD_OUT.getCode(), ex.getCode());
        verify(userCouponMapper, never()).insert(any(UserCoupon.class));
    }

    @Test
    void receive_newcomerWithin30Days_ok() {
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setType(1);
        when(couponMapper.selectById(1L)).thenReturn(c);
        User u = new User();
        u.setId(100L);
        u.setCreateTime(LocalDateTime.now().minusDays(29));
        when(userMapper.selectById(100L)).thenReturn(u);
        when(couponMapper.update(isNull(), any())).thenReturn(1);
        when(userCouponMapper.insert(any(UserCoupon.class))).thenReturn(1);

        assertDoesNotThrow(() -> service.receive(100L, 1L));
    }

    @Test
    void receive_newcomerExpiredAndHasPaidOrder_rejected() {
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setType(1);
        when(couponMapper.selectById(1L)).thenReturn(c);
        User u = new User();
        u.setId(100L);
        u.setCreateTime(LocalDateTime.now().minusDays(31));
        when(userMapper.selectById(100L)).thenReturn(u);
        when(orderMapper.selectCount(any())).thenReturn(2L);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.receive(100L, 1L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(couponMapper, never()).update(isNull(), any());
    }

    @Test
    void receive_newcomerOldButNoPaidOrder_ok() {
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setType(1);
        when(couponMapper.selectById(1L)).thenReturn(c);
        User u = new User();
        u.setId(100L);
        u.setCreateTime(LocalDateTime.now().minusDays(90));
        when(userMapper.selectById(100L)).thenReturn(u);
        when(orderMapper.selectCount(any())).thenReturn(0L);
        when(couponMapper.update(isNull(), any())).thenReturn(1);
        when(userCouponMapper.insert(any(UserCoupon.class))).thenReturn(1);

        assertDoesNotThrow(() -> service.receive(100L, 1L));
    }

    @Test
    void listAvailable_hidesNewcomerForIneligibleUser() {
        Coupon newcomer = coupon("{\"discount\":10}");
        newcomer.setId(1L);
        newcomer.setType(1);
        Coupon normal = coupon("{\"discount\":10}");
        normal.setId(2L);
        normal.setType(2);
        when(couponMapper.selectList(any())).thenReturn(List.of(newcomer, normal));
        when(userCouponMapper.selectList(any())).thenReturn(List.of());
        User u = new User();
        u.setId(100L);
        u.setCreateTime(LocalDateTime.now().minusDays(60));
        when(userMapper.selectById(100L)).thenReturn(u);
        when(orderMapper.selectCount(any())).thenReturn(1L);

        List<Coupon> result = service.listAvailable(100L);

        assertEquals(1, result.size());
        assertEquals(2L, result.get(0).getId());
    }

    // ==================== releaseByOrderId ====================

    @Test
    void releaseByOrderId_resetsUsedCoupon() {
        when(userCouponMapper.update(isNull(), any())).thenReturn(1);
        assertDoesNotThrow(() -> service.releaseByOrderId(55L));
        verify(userCouponMapper).update(isNull(), any());
    }

    // ==================== M-02 适用范围校验 ====================

    @Test
    void calculateByUserCoupon_shopCouponMismatchShop_returnsZero() {
        // 店铺券（type=4, shopId=10）用于 shopId=20 的下单分组 → 不抵扣
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setType(4);
        c.setShopId(10L);
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 100L));
        when(couponMapper.selectById(1L)).thenReturn(c);

        assertEquals(BigDecimal.ZERO,
                service.calculateDiscountByUserCoupon(7L, new BigDecimal("150"), 100L, 20L, List.of(1L)));
    }

    @Test
    void calculateByUserCoupon_shopCouponMatchShop_returnsDiscount() {
        // 店铺券匹配分组店铺 → 正常抵扣
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setType(4);
        c.setShopId(10L);
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 100L));
        when(couponMapper.selectById(1L)).thenReturn(c);

        assertEquals(new BigDecimal("20.00"),
                service.calculateDiscountByUserCoupon(7L, new BigDecimal("150"), 100L, 10L, List.of(1L)));
    }

    @Test
    void calculateByUserCoupon_categoryCouponMismatchCategory_returnsZero() {
        // 品类券（type=3, categoryId=5）用于不含该品类的分组 → 不抵扣
        Coupon c = coupon("{\"threshold\":100,\"discount\":20,\"categoryId\":5}");
        c.setType(3);
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 100L));
        when(couponMapper.selectById(1L)).thenReturn(c);

        assertEquals(BigDecimal.ZERO,
                service.calculateDiscountByUserCoupon(7L, new BigDecimal("150"), 100L, null, List.of(1L, 2L)));
    }

    @Test
    void calculateByUserCoupon_categoryCouponMatchCategory_returnsDiscount() {
        // 品类券匹配分组内品类 → 正常抵扣
        Coupon c = coupon("{\"threshold\":100,\"discount\":20,\"categoryId\":5}");
        c.setType(3);
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 100L));
        when(couponMapper.selectById(1L)).thenReturn(c);

        assertEquals(new BigDecimal("20.00"),
                service.calculateDiscountByUserCoupon(7L, new BigDecimal("150"), 100L, null, List.of(1L, 5L)));
    }

    @Test
    void calculateByUserCoupon_notOwner_returnsZero() {
        // M-02 修复①：他人优惠券不得用于本用户订单
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 999L));
        assertEquals(BigDecimal.ZERO,
                service.calculateDiscountByUserCoupon(7L, new BigDecimal("150"), 100L, null, null));
    }

    @Test
    void calculateByUserCoupon_usedStatus_returnsZero() {
        // M-02 修复②：已使用优惠券不抵扣
        UserCoupon uc = userCoupon(7L, 100L);
        uc.setStatus(1);
        when(userCouponMapper.selectById(7L)).thenReturn(uc);
        assertEquals(BigDecimal.ZERO,
                service.calculateDiscountByUserCoupon(7L, new BigDecimal("150"), 100L, null, null));
    }

    @Test
    void calculateByUserCoupon_expired_returnsZero() {
        // M-02 修复③：过期券不抵扣
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setValidTo(LocalDateTime.now().minusDays(1));
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 100L));
        when(couponMapper.selectById(1L)).thenReturn(c);
        assertEquals(BigDecimal.ZERO,
                service.calculateDiscountByUserCoupon(7L, new BigDecimal("150"), 100L, null, null));
    }

    @Test
    void receive_alreadyReceived_throws() {
        // M-03 修复验证：每人限领 1 张，已领取过（任何状态）则拒绝重复领取
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setStock(10);
        c.setReceivedCount(0);
        when(couponMapper.selectById(1L)).thenReturn(c);
        when(userCouponMapper.selectCount(any())).thenReturn(1L);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.receive(100L, 1L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        // 已领取时不得扣减库存
        verify(couponMapper, never()).update(any(), any());
    }

    @Test
    void receive_concurrentDuplicateKey_throws() {
        // 审计修复（P0-10）：TOCTOU 并发超领——两个请求同时通过"已领校验"，
        // 由唯一索引 uk_user_coupon(user_id, coupon_id) 兜底，捕获 DuplicateKeyException 转业务异常，
        // 事务随之回滚 received_count
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setStock(10);
        c.setReceivedCount(0);
        when(couponMapper.selectById(1L)).thenReturn(c);
        when(userCouponMapper.selectCount(any())).thenReturn(0L);
        when(couponMapper.update(isNull(), any())).thenReturn(1);
        when(userCouponMapper.insert(any(UserCoupon.class)))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("uk_user_coupon"));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.receive(100L, 1L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("限领"));
    }

    // ==================== 审计修复 P1-12：规则解析 / 过期流转 / 原子下线 ====================

    @Test
    void calculateDiscount_decimalDiscountNotTruncated() {
        // 审计修复（P1-12）：满减面额不再 intValue() 截断小数（19.9 曾被截成 19）
        assertEquals(0, new BigDecimal("19.90").compareTo(
                service.calculateDiscount("{\"threshold\":100,\"discount\":19.9}", new BigDecimal("150"))));
    }

    @Test
    void calculateDiscount_nonPositiveDiscount_returnsZero() {
        // 审计修复（P1-12）：discount<=0 视为非法规则（负折扣会反向抬高应付金额）
        assertEquals(BigDecimal.ZERO,
                service.calculateDiscount("{\"threshold\":100,\"discount\":0}", new BigDecimal("150")));
        assertEquals(BigDecimal.ZERO,
                service.calculateDiscount("{\"threshold\":100,\"discount\":-5}", new BigDecimal("150")));
    }

    @Test
    void calculateDiscount_cappedAtGoodsAmount() {
        // 审计修复（P1-12）：抵扣不得超过参与金额（防止侵蚀运费/其他商品金额）
        assertEquals(0, new BigDecimal("150").compareTo(
                service.calculateDiscount("{\"threshold\":100,\"discount\":500}", new BigDecimal("150"))));
    }

    @Test
    void offline_atomicSingleSql_noReadModifyWrite() {
        // 审计修复（P1-12）：下线改为单条原子 SQL（SET stock = received_count），
        // 原实现 selectById → setStock → updateById 在并发领取下会覆盖回旧值
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        when(couponMapper.selectById(1L)).thenReturn(c);
        when(couponMapper.update(isNull(), any())).thenReturn(1);

        service.offline(1L);

        verify(couponMapper).update(isNull(), any());
        verify(couponMapper, never()).updateById(any());
    }

    @Test
    void offline_notFound_throws() {
        when(couponMapper.selectById(1L)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.offline(1L));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void offline_updateMissed_throws() {
        // 已软删/并发删除：原子更新影响 0 行 → 抛 NOT_FOUND
        when(couponMapper.selectById(1L)).thenReturn(coupon("{\"threshold\":100,\"discount\":20}"));
        when(couponMapper.update(isNull(), any())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.offline(1L));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void expireUserCoupons_marksExpiredUnused() {
        // 审计修复（P1-12）：定时/懒过期批量把已过 valid_to 的未使用券置为已过期(2)
        when(userCouponMapper.update(isNull(), any())).thenReturn(3);

        int updated = service.expireUserCoupons();

        assertEquals(3, updated);
        verify(userCouponMapper).update(isNull(), any());
    }

    @Test
    void listAvailable_filtersValidFrom() {
        // 审计修复（P1-12）：未到领取开始时间的券不得出现在"可领取"列表
        when(couponMapper.selectList(any())).thenReturn(List.of());
        when(userCouponMapper.selectList(any())).thenReturn(List.of());

        service.listAvailable(100L);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
        verify(couponMapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertTrue(sql.contains("valid_from"), "可领取列表必须过滤 valid_from，实际 SQL: " + sql);
        assertTrue(sql.contains("valid_to"), "可领取列表必须过滤 valid_to，实际 SQL: " + sql);
    }

    @Test
    void create_missingValidTo_throws() {
        // 审计修复（P1-12）：有效期必填（validTo 为空时 receive() 过期校验会 NPE）
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setName("测试券");
        c.setType(2);
        c.setValidFrom(LocalDateTime.now());
        c.setValidTo(null);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(c));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(couponMapper, never()).insert(any());
    }

    @Test
    void create_blankRule_throws() {
        // 审计修复（P1-12）：discount_rule 必填（空规则券永不产生抵扣）
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setName("测试券");
        c.setType(2);
        c.setDiscountRule("  ");

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(c));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(couponMapper, never()).insert(any());
    }

    @Test
    void create_nonNumericThreshold_throwsParamError() {
        // #32：{"threshold":"abc"} 不能 NPE 落成 SYSTEM_BUSY，应返回参数错误
        Coupon c = coupon("{\"threshold\":\"abc\",\"discount\":10}");
        c.setName("非法门槛券");
        c.setType(2);
        c.setValidFrom(LocalDateTime.now().minusDays(1));
        c.setValidTo(LocalDateTime.now().plusDays(7));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(c));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(couponMapper, never()).insert(any());
    }

    @Test
    void create_validCoupon_inserts() {
        Coupon c = coupon("{\"threshold\":100,\"discount\":20}");
        c.setName("测试券");
        c.setType(2);
        c.setValidFrom(LocalDateTime.now().minusDays(1));
        c.setValidTo(LocalDateTime.now().plusDays(7));

        service.create(c);

        verify(couponMapper).insert(c);
    }

    @Test
    void create_amountScaleExceedsTwoDecimals_throws() {
        // #25 L-9：营销金额/折扣率最多两位小数
        Coupon c = coupon("{\"threshold\":100,\"discount\":20.123}");
        c.setName("精度测试券");
        c.setType(2);
        c.setValidFrom(LocalDateTime.now().minusDays(1));
        c.setValidTo(LocalDateTime.now().plusDays(7));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(c));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(couponMapper, never()).insert(any());
    }

    @Test
    void update_receivedCoupon_ruleFormatEquivalent_allowed() {
        // #25 L-10：已领取券规则按键顺序/空白/数值尾零规范化比较，语义一致应允许更新
        LocalDateTime from = LocalDateTime.now().minusDays(1);
        LocalDateTime to = LocalDateTime.now().plusDays(7);
        Coupon existing = coupon("{\"discount\":20,\"threshold\":100}");
        existing.setName("已领券");
        existing.setType(2);
        existing.setReceivedCount(5);
        existing.setValidFrom(from);
        existing.setValidTo(to);
        Coupon incoming = coupon("{ \"threshold\" : 100.00, \"discount\" : 20.0 }");
        incoming.setId(1L);
        incoming.setName("已领券");
        incoming.setType(2);
        incoming.setReceivedCount(5);
        incoming.setValidFrom(from);
        incoming.setValidTo(to);
        when(couponMapper.selectById(1L)).thenReturn(existing);

        assertDoesNotThrow(() -> service.update(incoming));
        verify(couponMapper).updateById(incoming);
    }

    @Test
    void update_receivedCoupon_ruleChanged_throws() {
        // #25 L-10：已领取券语义变更（面额 20 -> 10）必须拒绝
        LocalDateTime from = LocalDateTime.now().minusDays(1);
        LocalDateTime to = LocalDateTime.now().plusDays(7);
        Coupon existing = coupon("{\"threshold\":100,\"discount\":20}");
        existing.setName("已领券");
        existing.setType(2);
        existing.setReceivedCount(5);
        existing.setValidFrom(from);
        existing.setValidTo(to);
        Coupon incoming = coupon("{\"threshold\":100,\"discount\":10}");
        incoming.setId(1L);
        incoming.setName("已领券");
        incoming.setType(2);
        incoming.setReceivedCount(5);
        incoming.setValidFrom(from);
        incoming.setValidTo(to);
        when(couponMapper.selectById(1L)).thenReturn(existing);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.update(incoming));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(couponMapper, never()).updateById(any(Coupon.class));
    }

    // ==================== 第10批 P0：品类券字符串 categoryId 兼容 ====================

    @Test
    void calculateByUserCoupon_categoryCouponStringCategoryId_returnsDiscount() {
        // 雪花 ID 以字符串形式存入规则 JSON，仍需正确命中品类
        Coupon c = coupon("{\"threshold\":100,\"discount\":20,\"categoryId\":\"500000000000000005\"}");
        c.setType(3);
        when(userCouponMapper.selectById(7L)).thenReturn(userCoupon(7L, 100L));
        when(couponMapper.selectById(1L)).thenReturn(c);

        assertEquals(new BigDecimal("20.00"),
                service.calculateDiscountByUserCoupon(7L, new BigDecimal("150"), 100L, null,
                        List.of(1L, 500000000000000005L)));
    }

    @Test
    void create_categoryCouponInvalidCategoryId_throws() {
        // 非法 categoryId 必须在保存阶段即拦截，避免结算时静默变成 0 折扣
        Coupon c = coupon("{\"threshold\":100,\"discount\":20,\"categoryId\":\"not-a-number\"}");
        c.setName("非法品类券");
        c.setType(3);
        c.setValidFrom(LocalDateTime.now().minusDays(1));
        c.setValidTo(LocalDateTime.now().plusDays(7));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(c));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(couponMapper, never()).insert(any());
    }

    // ==================== helpers ====================

    private static Coupon coupon(String rule) {
        Coupon c = new Coupon();
        c.setId(1L);
        c.setDiscountRule(rule);
        c.setValidTo(LocalDateTime.now().plusDays(7));
        c.setIsDeleted(0);
        c.setStock(100);
        c.setReceivedCount(0);
        return c;
    }

    @Test
    void delete_usesDeleteById_notUpdateById() {
        // 第6批 P0-1：isDeleted 为 @TableLogic 字段，删除必须走 deleteById 而非 setIsDeleted+updateById
        service.delete(7L);
        verify(couponMapper).deleteById(7L);
        verify(couponMapper, never()).updateById(any());
        verify(couponMapper, never()).update(any(), any());
    }

    private static UserCoupon userCoupon(Long id, Long userId) {
        UserCoupon uc = new UserCoupon();
        uc.setId(id);
        uc.setUserId(userId);
        uc.setCouponId(1L);
        uc.setStatus(0);
        return uc;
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
