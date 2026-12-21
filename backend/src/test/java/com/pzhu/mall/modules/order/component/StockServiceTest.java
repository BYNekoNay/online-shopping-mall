package com.pzhu.mall.modules.order.component;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.order.entity.StockCompensation;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.StockCompensationMapper;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * StockService 单元测试（防超卖核心：Redis 预扣减 + 懒加载 + 归还）。
 * <p>覆盖 docs/32 批次1 的 O-T01~06 用例：库存充足/不足/懒加载/回滚/锁竞争/低库存预警。</p>
 */
class StockServiceTest {

    private RedissonClient redissonClient;
    private StringRedisTemplate stringRedisTemplate;
    private ValueOperations<String, String> valueOperations;
    private SkuMapper skuMapper;
    private ProductMapper productMapper;
    private OrderItemMapper orderItemMapper;
    private StockCompensationMapper stockCompensationMapper;
    private RLock lock;
    private StockService service;

    @BeforeEach
    void setUp() throws InterruptedException {
        redissonClient = mock(RedissonClient.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        skuMapper = mock(SkuMapper.class);
        productMapper = mock(ProductMapper.class);
        orderItemMapper = mock(OrderItemMapper.class);
        stockCompensationMapper = mock(StockCompensationMapper.class);
        lock = mock(RLock.class);
        service = new StockService();
        inject(service, "redissonClient", redissonClient);
        inject(service, "stringRedisTemplate", stringRedisTemplate);
        inject(service, "skuMapper", skuMapper);
        inject(service, "productMapper", productMapper);
        inject(service, "orderItemMapper", orderItemMapper);
        inject(service, "stockCompensationMapper", stockCompensationMapper);
        inject(service, "lockWaitSeconds", 3L);
        inject(service, "lockLeaseSeconds", 10L);
        inject(service, "alertThreshold", 10);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
    }

    // ==================== deduct（SKU 维度） ====================

    @Test
    void deduct_stockSufficient_returnsTrue() {
        // Redis 已有库存 100，扣 1 → 剩余 99
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(true);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(99L);

        boolean ok = service.deduct(1L, 1);

        assertTrue(ok);
        // 懒加载不应触发（key 已存在）
        verify(skuMapper, never()).selectById(anyLong());
    }

    @Test
    void deduct_stockInsufficient_returnsFalse() {
        // Redis 库存 5，扣 10 → Lua 返回 -1
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(true);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(-1L);

        boolean ok = service.deduct(1L, 10);

        assertFalse(ok);
    }

    @Test
    void deduct_keyAbsent_loadsFallbackFromSku() {
        // Redis 无 key → 从 DB 懒加载 sku.stock=50，扣 3
        Sku sku = new Sku();
        sku.setId(1L);
        sku.setStock(50);
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(false);
        when(skuMapper.selectById(1L)).thenReturn(sku);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(47L);

        boolean ok = service.deduct(1L, 3);

        assertTrue(ok);
        verify(skuMapper).selectById(1L);
        // 扣减数量与懒加载初始值作为参数传入 Lua
        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:1")),
                eq("3"), eq("50"));
    }

    @Test
    void deduct_keyAbsent_skuNotExist_fallbackZero() {
        // SKU 不存在 → fallback=0 → Lua 返回 -1 → false
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(false);
        when(skuMapper.selectById(1L)).thenReturn(null);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(-1L);

        boolean ok = service.deduct(1L, 1);

        assertFalse(ok);
        verify(stringRedisTemplate).execute(any(), anyList(), eq("1"), eq("0"));
    }

    @Test
    void deduct_executeReturnsNull_returnsFalse() {
        // SB-02 防御路径：Redis execute 返回 null → 按失败处理
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(true);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(null);

        boolean ok = service.deduct(1L, 1);

        assertFalse(ok);
    }

    @Test
    void deduct_lowStock_alertLogged() {
        // 剩余 8 ≤ threshold 10 → 记低库存警告（返回仍 true）
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(true);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(8L);

        boolean ok = service.deduct(1L, 1);

        assertTrue(ok);
    }

    @Test
    void deduct_lockNotAcquired_throwsSystemBusy() throws InterruptedException {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.deduct(1L, 1));
        assertEquals(ErrorCode.SYSTEM_BUSY.getCode(), ex.getCode());
    }

    @Test
    void deduct_lockInterrupted_throwsSystemBusy() throws InterruptedException {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenThrow(new InterruptedException("interrupt"));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.deduct(1L, 1));
        assertEquals(ErrorCode.SYSTEM_BUSY.getCode(), ex.getCode());
        // 中断标志复位
        assertTrue(Thread.interrupted());
    }

    // ==================== deductProduct（商品维度） ====================

    @Test
    void deductProduct_stockSufficient_returnsTrue() {
        when(stringRedisTemplate.hasKey("mall:stock:product:10")).thenReturn(true);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(9L);

        boolean ok = service.deductProduct(10L, 1);

        assertTrue(ok);
        verify(productMapper, never()).selectById(anyLong());
    }

    @Test
    void deductProduct_keyAbsent_loadsFromProduct() {
        Product p = new Product();
        p.setId(10L);
        p.setStock(20);
        when(stringRedisTemplate.hasKey("mall:stock:product:10")).thenReturn(false);
        when(productMapper.selectById(10L)).thenReturn(p);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(19L);

        boolean ok = service.deductProduct(10L, 1);

        assertTrue(ok);
        verify(productMapper).selectById(10L);
        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:product:10")),
                eq("1"), eq("20"));
    }

    // ==================== rollback / rollbackProduct ====================

    @Test
    void rollback_usesLuaExecute_notIncrement() throws InterruptedException {
        // 审计修复（P0-2）：归还改用 Lua（仅 key 已存在时 INCRBY），不得再直接 INCRBY
        service.rollback(1L, 5);

        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:1")), eq("5"));
        verify(stringRedisTemplate, never()).opsForValue();
        // 审计修复（P1-3）：不得再使用无参 lock.lock()（无限阻塞），必须是限时 tryLock + watchdog
        verify(lock, never()).lock();
        verify(lock).tryLock(eq(3L), eq(-1L), any(TimeUnit.class));
    }

    @Test
    void rollback_lockNotAcquired_throwsSystemBusy() throws InterruptedException {
        // 审计修复（P1-3）：归还获取锁失败必须报错（由上层事务/重试兜底），不得无限等待
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.rollback(1L, 5));
        assertEquals(ErrorCode.SYSTEM_BUSY.getCode(), ex.getCode());
        verify(stringRedisTemplate, never()).execute(any(), anyList(), anyString());
    }

    @Test
    void rollback_lockInterrupted_throwsSystemBusy() throws InterruptedException {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class)))
                .thenThrow(new InterruptedException("interrupt"));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.rollback(1L, 5));
        assertEquals(ErrorCode.SYSTEM_BUSY.getCode(), ex.getCode());
        assertTrue(Thread.interrupted());
    }

    @Test
    void deduct_usesWatchdogLease() throws InterruptedException {
        // 审计修复（P1-3）：扣减锁租期必须传 -1（启用 Redisson watchdog 自动续期），
        // 固定租期会让耗时超过租期的临界区失去互斥保护
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(true);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString())).thenReturn(99L);

        service.deduct(1L, 1);

        verify(lock).tryLock(eq(3L), eq(-1L), any(TimeUnit.class));
    }

    @Test
    void rollback_zeroQuantity_skips() {
        service.rollback(1L, 0);

        verify(stringRedisTemplate, never()).opsForValue();
        verify(lock, never()).lock();
    }

    @Test
    void rollbackProduct_usesLuaExecute() {
        service.rollbackProduct(10L, 3);

        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:product:10")), eq("3"));
        verify(stringRedisTemplate, never()).opsForValue();
    }

    @Test
    void rollback_quantityNegative_skips() {
        service.rollback(1L, -1);

        verify(stringRedisTemplate, never()).opsForValue();
    }

    @Test
    void rollback_scriptGuardsMissingKey() throws Exception {
        // 审计修复（P0-2）核心断言：归还脚本必须"先判 EXISTS 再 INCRBY"，
        // 否则 key 不存在时被初始化为 qty，可售库存被永久锁死
        var field = StockService.class.getDeclaredField("RESTORE_IF_EXISTS_SCRIPT");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var script = (org.springframework.data.redis.core.script.DefaultRedisScript<Long>) field.get(null);
        String lua = script.getScriptAsString();

        assertTrue(lua.contains("EXISTS"), "脚本必须判断 key 是否存在: " + lua);
        assertTrue(lua.contains("INCRBY"), "脚本必须在 key 存在时累加: " + lua);
        assertTrue(lua.indexOf("EXISTS") < lua.indexOf("INCRBY"), "必须先判存在再累加: " + lua);
        assertTrue(lua.contains("else return 0"), "key 不存在时不得写入: " + lua);
    }

    // ==================== 锁释放 ====================

    @Test
    void deduct_releasesLockInFinally() {
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(true);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(99L);

        service.deduct(1L, 1);

        verify(lock).unlock();
    }

    @Test
    void deduct_insufficient_releasesLock() {
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(true);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(-1L);

        service.deduct(1L, 10);

        verify(lock).unlock();
    }

    // ==================== 负数量防护（安全修复） ====================

    @Test
    void deduct_negativeQuantity_throwsBeforeTouchingRedis() {
        // 安全修复验证：负数量此前会被 Lua 放行并把库存"减负"为增加，必须在入口直接拒绝
        BusinessException ex = assertThrows(BusinessException.class, () -> service.deduct(1L, -5));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(redissonClient, never()).getLock(anyString());
        verify(stringRedisTemplate, never()).execute(any(), anyList(), anyString(), anyString());
    }

    @Test
    void deduct_zeroQuantity_throwsBeforeTouchingRedis() {
        BusinessException ex = assertThrows(BusinessException.class, () -> service.deduct(1L, 0));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(stringRedisTemplate, never()).execute(any(), anyList(), anyString(), anyString());
    }

    @Test
    void deductProduct_negativeQuantity_throwsBeforeTouchingRedis() {
        BusinessException ex = assertThrows(BusinessException.class, () -> service.deductProduct(1L, -1));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(stringRedisTemplate, never()).execute(any(), anyList(), anyString(), anyString());
    }

    // ==================== F-01：懒加载扣除未支付预留 ====================

    @Test
    void deduct_keyAbsent_subtractsUnpaidReservation() {
        // F-01：DB 库存 50、未支付订单已预留 8 → 懒加载可售量必须为 42，
        // 否则商家改库存失效 key 后已预留的 8 件会被再次售出
        Sku sku = new Sku();
        sku.setId(1L);
        sku.setStock(50);
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(false);
        when(skuMapper.selectById(1L)).thenReturn(sku);
        when(orderItemMapper.sumUnpaidReservedBySku(1L)).thenReturn(8);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(39L);

        boolean ok = service.deduct(1L, 3);

        assertTrue(ok);
        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:1")),
                eq("3"), eq("42"));
    }

    @Test
    void deduct_keyAbsent_reservationExceedsStock_fallbackZero() {
        // 预留量超过账面库存（商家改小库存等）时可售量下限为 0，不得为负
        Sku sku = new Sku();
        sku.setId(1L);
        sku.setStock(5);
        when(stringRedisTemplate.hasKey("mall:stock:1")).thenReturn(false);
        when(skuMapper.selectById(1L)).thenReturn(sku);
        when(orderItemMapper.sumUnpaidReservedBySku(1L)).thenReturn(8);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(-1L);

        assertFalse(service.deduct(1L, 1));
        verify(stringRedisTemplate).execute(any(), anyList(), eq("1"), eq("0"));
    }

    @Test
    void deductProduct_keyAbsent_subtractsUnpaidReservation() {
        Product p = new Product();
        p.setId(10L);
        p.setStock(20);
        when(stringRedisTemplate.hasKey("mall:stock:product:10")).thenReturn(false);
        when(productMapper.selectById(10L)).thenReturn(p);
        when(orderItemMapper.sumUnpaidReservedByProduct(10L)).thenReturn(5);
        when(stringRedisTemplate.execute(any(), anyList(), anyString(), anyString()))
                .thenReturn(14L);

        assertTrue(service.deductProduct(10L, 1));
        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:product:10")),
                eq("1"), eq("15"));
    }

    // ==================== F-01：商家改库存差值调整 ====================

    @Test
    void adjustSkuStock_executesDeltaScriptUnderLock() throws InterruptedException {
        service.adjustSkuStock(1L, -3);

        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:1")), eq("-3"));
        verify(lock).tryLock(eq(3L), eq(-1L), any(TimeUnit.class));
        verify(lock).unlock();
    }

    @Test
    void adjustSkuStock_zeroDelta_skips() {
        service.adjustSkuStock(1L, 0);

        verify(stringRedisTemplate, never()).execute(any(), anyList(), anyString());
        verify(redissonClient, never()).getLock(anyString());
    }

    @Test
    void adjustProductStock_lockNotAcquired_throwsSystemBusy() throws InterruptedException {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.adjustProductStock(10L, 5));
        assertEquals(ErrorCode.SYSTEM_BUSY.getCode(), ex.getCode());
    }

    // ==================== F-04：归还失败补偿记录 ====================

    @Test
    void rollbackWithCompensation_success_noCompensationRecord() {
        service.rollbackWithCompensation(1L, 5);

        verify(stringRedisTemplate).execute(any(), eq(Collections.singletonList("mall:stock:1")), eq("5"));
        verify(stockCompensationMapper, never()).insert(any());
    }

    @Test
    void rollbackWithCompensation_lockFail_recordsCompensation() throws InterruptedException {
        // 归还抢锁失败（Redis 抖动）→ 不抛异常，落补偿记录待定时任务重试
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        assertDoesNotThrow(() -> service.rollbackWithCompensation(1L, 5));

        ArgumentCaptor<StockCompensation> captor = ArgumentCaptor.forClass(StockCompensation.class);
        verify(stockCompensationMapper).insert(captor.capture());
        StockCompensation record = captor.getValue();
        assertEquals(StockCompensation.DIMENSION_SKU, record.getDimension());
        assertEquals(1L, record.getTargetId());
        assertEquals(5, record.getQuantity());
        assertEquals(StockCompensation.STATUS_PENDING, record.getStatus());
        assertEquals(0, record.getRetryCount());
    }

    @Test
    void rollbackProductWithCompensation_redisFail_recordsCompensation() {
        when(stringRedisTemplate.execute(any(), anyList(), anyString()))
                .thenThrow(new RuntimeException("redis down"));

        assertDoesNotThrow(() -> service.rollbackProductWithCompensation(10L, 3));

        ArgumentCaptor<StockCompensation> captor = ArgumentCaptor.forClass(StockCompensation.class);
        verify(stockCompensationMapper).insert(captor.capture());
        assertEquals(StockCompensation.DIMENSION_PRODUCT, captor.getValue().getDimension());
        assertEquals(10L, captor.getValue().getTargetId());
        assertEquals(3, captor.getValue().getQuantity());
    }

    // ==================== F-04：库存对账 ====================

    @Test
    void reconcileSku_drift_correctedToSellable() {
        Sku sku = new Sku();
        sku.setId(1L);
        sku.setStock(50);
        when(skuMapper.selectById(1L)).thenReturn(sku);
        when(orderItemMapper.sumUnpaidReservedBySku(1L)).thenReturn(8);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("mall:stock:1")).thenReturn("30");

        assertTrue(service.reconcileSku(1L));
        verify(valueOperations).set("mall:stock:1", "42");
    }

    @Test
    void reconcileSku_noDrift_returnsFalse() {
        Sku sku = new Sku();
        sku.setId(1L);
        sku.setStock(50);
        when(skuMapper.selectById(1L)).thenReturn(sku);
        when(orderItemMapper.sumUnpaidReservedBySku(1L)).thenReturn(8);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("mall:stock:1")).thenReturn("42");

        assertFalse(service.reconcileSku(1L));
        verify(valueOperations, never()).set(anyString(), anyString());
    }

    @Test
    void reconcileSku_keyAbsent_returnsFalse() {
        // key 不存在时对账不主动创建，留给懒加载按正确口径重建
        Sku sku = new Sku();
        sku.setId(1L);
        sku.setStock(50);
        when(skuMapper.selectById(1L)).thenReturn(sku);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("mall:stock:1")).thenReturn(null);

        assertFalse(service.reconcileSku(1L));
        verify(valueOperations, never()).set(anyString(), anyString());
    }

    @Test
    void reconcileSku_skuDeleted_deletesStaleKey() {
        when(skuMapper.selectById(1L)).thenReturn(null);
        when(stringRedisTemplate.delete("mall:stock:1")).thenReturn(true);

        assertTrue(service.reconcileSku(1L));
        verify(stringRedisTemplate).delete("mall:stock:1");
    }

    @Test
    void reconcileProduct_drift_correctedToSellable() {
        Product p = new Product();
        p.setId(10L);
        p.setStock(20);
        when(productMapper.selectById(10L)).thenReturn(p);
        when(orderItemMapper.sumUnpaidReservedByProduct(10L)).thenReturn(5);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("mall:stock:product:10")).thenReturn("99");

        assertTrue(service.reconcileProduct(10L));
        verify(valueOperations).set("mall:stock:product:10", "15");
    }

    @Test
    void reconcileAllExistingKeys_parsesSkuAndProductKeys() {
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.Cursor<String> cursor =
                mock(org.springframework.data.redis.core.Cursor.class);
        when(stringRedisTemplate.scan(any())).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, true, false);
        when(cursor.next()).thenReturn("mall:stock:1", "mall:stock:product:10");

        Sku sku = new Sku();
        sku.setId(1L);
        sku.setStock(50);
        when(skuMapper.selectById(1L)).thenReturn(sku);
        Product p = new Product();
        p.setId(10L);
        p.setStock(20);
        when(productMapper.selectById(10L)).thenReturn(p);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("mall:stock:1")).thenReturn("50");
        when(valueOperations.get("mall:stock:product:10")).thenReturn("5");

        int adjusted = service.reconcileAllExistingKeys();

        assertEquals(1, adjusted);
        verify(valueOperations).set("mall:stock:product:10", "20");
        verify(valueOperations, never()).set(eq("mall:stock:1"), anyString());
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
