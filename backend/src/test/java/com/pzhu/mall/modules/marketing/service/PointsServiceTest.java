package com.pzhu.mall.modules.marketing.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.marketing.entity.PointsRecord;
import com.pzhu.mall.modules.marketing.mapper.PointsRecordMapper;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * 6.4 PointsService 单元测试。
 * <p>覆盖抵扣额度计算、原子扣减（并发防负数）、支付发放（HALF_UP）、
 * 退款扣回（H-11：扣减失败不记流水）。</p>
 */
class PointsServiceTest {

    private UserMapper userMapper;
    private PointsRecordMapper pointsRecordMapper;
    private PointsService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, User.class);
        TableInfoHelper.initTableInfo(assistant, PointsRecord.class);
    }

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        pointsRecordMapper = mock(PointsRecordMapper.class);
        service = new PointsService();
        inject(service, "userMapper", userMapper);
        inject(service, "pointsRecordMapper", pointsRecordMapper);
    }

    // ==================== calculateDeduct ====================

    @Test
    void calculateDeduct_limitedByPoints() {
        // 500 积分 → 5.00 元；商品 20 元 → 上限 10 元；取小 = 5.00
        when(userMapper.selectById(1L)).thenReturn(user(500));
        BigDecimal[] r = service.calculateDeduct(1L, new BigDecimal("20"));
        assertEquals(new BigDecimal("5.00"), r[0]);
        assertEquals(new BigDecimal(500), r[1]);
    }

    @Test
    void calculateDeduct_limitedByGoodsAmount() {
        // 100000 积分 → 1000 元；商品 20 元 → 上限 10 元
        when(userMapper.selectById(1L)).thenReturn(user(100000));
        BigDecimal[] r = service.calculateDeduct(1L, new BigDecimal("20"));
        // 审计修复（P1-12）：byAmount 统一保留 2 位小数（DOWN），避免 3 位小数穿透到订单金额
        assertEquals(new BigDecimal("10.00"), r[0]);
        assertEquals(new BigDecimal(1000), r[1]);
    }

    @Test
    void calculateDeduct_byAmountRoundsDownToTwoDecimals() {
        // 审计修复（P1-12）：金额上限按分向下取整（0.5×19.999=9.9995 → 9.99）
        when(userMapper.selectById(1L)).thenReturn(user(100000));
        BigDecimal[] r = service.calculateDeduct(1L, new BigDecimal("19.999"));
        assertEquals(new BigDecimal("9.99"), r[0]);
        assertEquals(2, r[0].scale());
    }

    @Test
    void calculateDeduct_userMissing_returnsZero() {
        when(userMapper.selectById(1L)).thenReturn(null);
        BigDecimal[] r = service.calculateDeduct(1L, new BigDecimal("20"));
        assertEquals(BigDecimal.ZERO, r[0]);
        assertEquals(BigDecimal.ZERO, r[1]);
    }

    // ==================== settleDeduct ====================

    @Test
    void settleDeduct_success_writesNegativeRecord() {
        when(userMapper.update(isNull(), any())).thenReturn(1);

        service.settleDeduct(1L, 300, 55L);

        ArgumentCaptor<PointsRecord> captor = ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertEquals(-300, captor.getValue().getChangeAmount());
        // #13 H1：流水同时记录实际作用于余额的变动
        assertEquals(-300, captor.getValue().getActualDeduct());
        assertEquals(2, captor.getValue().getType());
        assertEquals(55L, captor.getValue().getRelatedOrderId());
    }

    @Test
    void settleDeduct_insufficientPoints_throws() {
        // 原子 UPDATE（points >= ?）影响 0 行且用户存在 → 积分不足
        when(userMapper.update(isNull(), any())).thenReturn(0);
        when(userMapper.selectById(1L)).thenReturn(user(10));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleDeduct(1L, 300, 55L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    @Test
    void settleDeduct_userMissing_throws() {
        when(userMapper.update(isNull(), any())).thenReturn(0);
        when(userMapper.selectById(1L)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.settleDeduct(1L, 300, 55L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    @Test
    void settleDeduct_zeroPoints_noop() {
        service.settleDeduct(1L, 0, 55L);
        verify(userMapper, never()).update(any(), any());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    // ==================== settleEarn ====================

    @Test
    void settleEarn_halfUpRounding() {
        // M9 修复验证：199.5 → HALF_UP → 200（旧 ROUND_DOWN 为 199）
        service.settleEarn(55L, 1L, new BigDecimal("199.50"));

        verify(userMapper).update(isNull(), any());
        ArgumentCaptor<PointsRecord> captor = ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertEquals(200, captor.getValue().getChangeAmount());
        assertEquals(200, captor.getValue().getActualDeduct());
        assertEquals(1, captor.getValue().getType());
    }

    @Test
    void settleEarn_zeroPoints_skips() {
        service.settleEarn(55L, 1L, new BigDecimal("0.40"));
        verify(userMapper, never()).update(any(), any());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    // ==================== clawback (H-11) ====================

    @Test
    void clawback_success_writesNegativeRecord() {
        PointsRecord earn = new PointsRecord();
        earn.setUserId(1L);
        earn.setChangeAmount(100);
        earn.setType(1);
        // F-11 修复：type=1 获取记录改走锁定读（FOR UPDATE），与过期清理串行化
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(Collections.singletonList(earn));
        when(userMapper.update(isNull(), any())).thenReturn(1);

        service.clawback(55L);

        verify(pointsRecordMapper).selectByOrderIdAndTypeForUpdate(55L, 1);
        ArgumentCaptor<PointsRecord> captor = ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertEquals(-100, captor.getValue().getChangeAmount());
        assertEquals(-100, captor.getValue().getActualDeduct());
        assertEquals(3, captor.getValue().getType());
        assertEquals(1L, captor.getValue().getUserId());
    }

    @Test
    void clawback_writeFails_noRecord() {
        // 安全修复后：仅当用户更新失败（用户不存在）才不写流水
        PointsRecord earn = new PointsRecord();
        earn.setUserId(1L);
        earn.setChangeAmount(100);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(Collections.singletonList(earn));
        when(userMapper.update(isNull(), any())).thenReturn(0);

        assertDoesNotThrow(() -> service.clawback(55L));
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    @Test
    void clawback_insufficientPoints_stillDeductsAndWritesRecord() {
        // 安全修复验证：积分不足时不再静默放弃，允许扣成负数（欠账）并始终写 type=3 流水
        PointsRecord earn = new PointsRecord();
        earn.setUserId(1L);
        earn.setChangeAmount(100);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(Collections.singletonList(earn));
        when(userMapper.update(isNull(), any())).thenReturn(1);

        assertDoesNotThrow(() -> service.clawback(55L));
        ArgumentCaptor<PointsRecord> captor = ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertEquals(-100, captor.getValue().getChangeAmount());
        assertEquals(-100, captor.getValue().getActualDeduct());
        assertEquals(3, captor.getValue().getType());
    }

    @Test
    void clawback_noEarnRecord_noop() {
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(Collections.emptyList());
        assertDoesNotThrow(() -> service.clawback(55L));
        verify(userMapper, never()).update(any(), any());
    }

    // ==================== 审计修复（P0-11）：clawback 幂等 + 失效原记录 ====================

    @Test
    void clawback_alreadyClawedBack_idempotentSkip() {
        // 同订单已存在 type=3 扣回流水 → 幂等跳过，防重复审核/并发二次扣分
        when(pointsRecordMapper.selectCount(any())).thenReturn(1L);

        service.clawback(55L);

        verify(pointsRecordMapper, never()).selectByOrderIdAndTypeForUpdate(any(), any());
        verify(userMapper, never()).update(any(), any());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void clawback_marksOriginalEarnRecordExpired() {
        // 扣回后原 type=1 获取记录必须标记 expired=1，否则积分到期任务会二次扣分
        PointsRecord earn = new PointsRecord();
        earn.setId(9L);
        earn.setUserId(1L);
        earn.setChangeAmount(100);
        earn.setType(1);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(Collections.singletonList(earn));
        when(userMapper.update(isNull(), any())).thenReturn(1);

        service.clawback(55L);

        var captor = ArgumentCaptor.forClass(
                com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(pointsRecordMapper).update(isNull(), captor.capture());
        String sqlSet = captor.getValue().getSqlSet();
        assertTrue(sqlSet.toLowerCase().contains("expired"),
                "应将原 type=1 记录标记 expired=1，实际: " + sqlSet);
    }

    @Test
    void clawback_concurrentDuplicateKey_throws() {
        // 唯一索引 uk_order_type(related_order_id, type) 兜底并发双扣：
        // 必须抛出业务异常以回滚本事务已执行的积分扣减
        PointsRecord earn = new PointsRecord();
        earn.setId(9L);
        earn.setUserId(1L);
        earn.setChangeAmount(100);
        earn.setType(1);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(Collections.singletonList(earn));
        when(userMapper.update(isNull(), any())).thenReturn(1);
        when(pointsRecordMapper.insert(any(PointsRecord.class)))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("uk_order_type"));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.clawback(55L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        // 事务回滚：原 type=1 记录不得被标记过期
        verify(pointsRecordMapper, never()).update(isNull(), any());
    }

    @Test
    void refundDeduct_concurrentDuplicateKey_throws() {
        // 唯一索引兜底并发双倍返还：抛出以回滚本事务已执行的积分返还
        when(pointsRecordMapper.selectCount(any())).thenReturn(0L);
        PointsRecord deduct = new PointsRecord();
        deduct.setUserId(1L);
        deduct.setChangeAmount(-500);
        deduct.setType(2);
        when(pointsRecordMapper.selectList(any())).thenReturn(Collections.singletonList(deduct));
        when(userMapper.update(isNull(), any())).thenReturn(1);
        when(pointsRecordMapper.insert(any(PointsRecord.class)))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("uk_order_type"));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.refundDeduct(55L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    // ==================== refundDeduct（H-5） ====================

    @Test
    void refundDeduct_success_returnsDeductedPoints() {
        // H-5 修复验证：type=2 抵扣流水（-500）→ 原子加回 500 + 写 type=4 返还流水
        when(pointsRecordMapper.selectCount(any())).thenReturn(0L);
        PointsRecord deduct = new PointsRecord();
        deduct.setUserId(1L);
        deduct.setChangeAmount(-500);
        deduct.setType(2);
        deduct.setRelatedOrderId(55L);
        when(pointsRecordMapper.selectList(any())).thenReturn(Collections.singletonList(deduct));
        when(userMapper.update(isNull(), any())).thenReturn(1);

        service.refundDeduct(55L);

        verify(userMapper).update(isNull(), any()); // points = points + 500
        ArgumentCaptor<PointsRecord> captor = ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertEquals(500, captor.getValue().getChangeAmount());
        assertEquals(500, captor.getValue().getActualDeduct());
        assertEquals(4, captor.getValue().getType());
        assertEquals(1L, captor.getValue().getUserId());
    }

    @Test
    void refundDeduct_noDeductRecord_noop() {
        when(pointsRecordMapper.selectCount(any())).thenReturn(0L);
        when(pointsRecordMapper.selectList(any())).thenReturn(Collections.emptyList());

        assertDoesNotThrow(() -> service.refundDeduct(55L));
        verify(userMapper, never()).update(any(), any());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    @Test
    void refundDeduct_alreadyReturned_idempotentSkip() {
        // 幂等验证：同订单已存在 type=4 返还记录时直接跳过，防止重复返还
        when(pointsRecordMapper.selectCount(any())).thenReturn(1L);

        service.refundDeduct(55L);

        verify(pointsRecordMapper, never()).selectList(any());
        verify(userMapper, never()).update(any(), any());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    // ==================== 第6批 P0-4：部分退款积分分摊 ====================

    @Test
    void clawbackForRefund_partialRatio_deductsProportionalDelta() {
        PointsRecord earned = new PointsRecord();
        earned.setId(10L);
        earned.setUserId(1L);
        earned.setChangeAmount(100);
        earned.setType(1);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(java.util.Collections.singletonList(earned));
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 3))
                .thenReturn(java.util.Collections.emptyList());
        when(userMapper.update(isNull(), any())).thenReturn(1);

        service.clawbackForRefund(55L, new java.math.BigDecimal("0.25"), false);

        // 应只扣回 100 * 0.25 = 25
        ArgumentCaptor<PointsRecord> captor = ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertEquals(-25, captor.getValue().getChangeAmount());
        assertEquals(3, captor.getValue().getType());
        assertEquals(55L, captor.getValue().getRelatedOrderId());
    }

    @Test
    void clawbackForRefund_alreadySettledSameRatio_isIdempotent() {
        PointsRecord earned = new PointsRecord();
        earned.setId(10L);
        earned.setUserId(1L);
        earned.setChangeAmount(100);
        earned.setType(1);
        PointsRecord existing = new PointsRecord();
        existing.setId(11L);
        existing.setChangeAmount(-25);
        existing.setType(3);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(java.util.Collections.singletonList(earned));
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 3))
                .thenReturn(java.util.Collections.singletonList(existing));

        service.clawbackForRefund(55L, new java.math.BigDecimal("0.25"), false);

        verify(userMapper, never()).update(any(), any());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    // ==================== F-11：过期清理与退款扣回串行化 ====================

    @Test
    void clawback_alreadyClearedByExpiry_skipsUserDeductionButWritesLedger() {
        // F-11 修复：type=1 记录已被过期任务清理（expired=1、无 type=3 流水）时，
        // 积分已由过期扣减完成，整单扣回只补记 type=3 流水对账，不得再扣用户积分（原实现会双扣）
        PointsRecord earn = new PointsRecord();
        earn.setId(9L);
        earn.setUserId(1L);
        earn.setChangeAmount(100);
        earn.setType(1);
        earn.setExpired(1);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(Collections.singletonList(earn));
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 3))
                .thenReturn(Collections.emptyList());

        service.clawback(55L);

        verify(userMapper, never()).update(any(), any());
        ArgumentCaptor<PointsRecord> captor = ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertEquals(-100, captor.getValue().getChangeAmount());
        // #13 H1：过期已清零时实际余额变动为 0，但记账流水仍写 -100 对账
        assertEquals(0, captor.getValue().getActualDeduct());
        assertEquals(3, captor.getValue().getType());
    }

    @Test
    void clawbackForRefund_alreadyClearedByExpiry_writesLedgerOnly() {
        // F-11 修复：部分退款扣回在获取记录已被过期清理时同样只补齐 type=3 流水，不重复扣减
        PointsRecord earned = new PointsRecord();
        earned.setId(10L);
        earned.setUserId(1L);
        earned.setChangeAmount(100);
        earned.setType(1);
        earned.setExpired(1);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(java.util.Collections.singletonList(earned));
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 3))
                .thenReturn(java.util.Collections.emptyList());

        service.clawbackForRefund(55L, new java.math.BigDecimal("0.50"), false);

        verify(userMapper, never()).update(any(), any());
        ArgumentCaptor<PointsRecord> captor = ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertEquals(-50, captor.getValue().getChangeAmount());
        assertEquals(0, captor.getValue().getActualDeduct());
        assertEquals(3, captor.getValue().getType());
    }

    @Test
    void clawback_lockingReadSeesExistingClawback_skips() {
        // F-11 修复：锁内复查发现 type=3 流水已存在（并发扣回先行提交）→ 跳过，不双扣
        PointsRecord earn = new PointsRecord();
        earn.setId(9L);
        earn.setUserId(1L);
        earn.setChangeAmount(100);
        earn.setType(1);
        PointsRecord clawed = new PointsRecord();
        clawed.setId(11L);
        clawed.setChangeAmount(-100);
        clawed.setType(3);
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 1))
                .thenReturn(Collections.singletonList(earn));
        when(pointsRecordMapper.selectByOrderIdAndTypeForUpdate(55L, 3))
                .thenReturn(Collections.singletonList(clawed));

        service.clawback(55L);

        verify(userMapper, never()).update(any(), any());
        verify(pointsRecordMapper, never()).insert(any(PointsRecord.class));
    }

    // ==================== C-2 积分有效期 ====================

    @Test
    void settleEarn_setsExpireTime() {
        // F-00：下单获取积分带 365 天 expire_time
        when(userMapper.update(isNull(), any())).thenReturn(1);
        service.settleEarn(1L, 100L, new java.math.BigDecimal("100"));
        org.mockito.ArgumentCaptor<PointsRecord> captor =
                org.mockito.ArgumentCaptor.forClass(PointsRecord.class);
        verify(pointsRecordMapper).insert(captor.capture());
        assertNotNull(captor.getValue().getExpireTime());
    }

    @Test
    void getExpiringPoints_sumsExpiringRecords() {
        // F-01：30 天内过期积分汇总正确
        PointsRecord r1 = new PointsRecord();
        r1.setChangeAmount(50);
        r1.setExpireTime(java.time.LocalDateTime.now().plusDays(10));
        PointsRecord r2 = new PointsRecord();
        r2.setChangeAmount(30);
        r2.setExpireTime(java.time.LocalDateTime.now().plusDays(20));
        when(pointsRecordMapper.selectList(any())).thenReturn(java.util.Arrays.asList(r1, r2));

        int expiring = service.getExpiringPoints(1L);

        assertEquals(80, expiring);
    }

    @Test
    void expirePoints_marksRecordsAndClears() {
        // F-02：清理过期积分 + 标记 expired=1（幂等）
        PointsRecord expired = new PointsRecord();
        expired.setId(9L);
        expired.setUserId(1L);
        expired.setChangeAmount(100);
        expired.setType(1);
        expired.setExpireTime(java.time.LocalDateTime.now().minusDays(1));
        when(pointsRecordMapper.selectList(any())).thenReturn(java.util.Collections.singletonList(expired));
        // 第6批 P1-8：原子占位 UPDATE ... WHERE id=? AND expired=0 返回 1 才计入扣减
        when(pointsRecordMapper.update(isNull(), any())).thenReturn(1);
        when(userMapper.update(isNull(), any())).thenReturn(1);

        service.expirePoints();

        verify(userMapper).update(isNull(), any());
        // 标记已清理（原子占位 update on pointsRecordMapper）
        verify(pointsRecordMapper).update(isNull(), any());
    }

    @Test
    void expirePoints_claimLostByOtherInstance_doesNotDeductAgain() {
        // 第6批 P1-8：并发场景下另一实例已抢占 expired=1 → 本实例 update 影响 0 行，不得再扣用户积分
        PointsRecord expired = new PointsRecord();
        expired.setId(9L);
        expired.setUserId(1L);
        expired.setChangeAmount(100);
        expired.setType(1);
        expired.setExpireTime(java.time.LocalDateTime.now().minusDays(1));
        when(pointsRecordMapper.selectList(any())).thenReturn(java.util.Collections.singletonList(expired));
        when(pointsRecordMapper.update(isNull(), any())).thenReturn(0);

        service.expirePoints();

        verify(userMapper, never()).update(isNull(), any());
    }

    @Test
    void expirePoints_noExpiredRecords_noop() {
        // F-03：无过期记录 → 无操作
        when(pointsRecordMapper.selectList(any())).thenReturn(java.util.Collections.emptyList());
        service.expirePoints();
        verify(userMapper, never()).update(isNull(), any());
    }

    // ==================== helpers ====================

    private static User user(int points) {
        User u = new User();
        u.setId(1L);
        u.setPoints(points);
        return u;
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
