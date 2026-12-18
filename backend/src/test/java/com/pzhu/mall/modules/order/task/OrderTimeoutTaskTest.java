package com.pzhu.mall.modules.order.task;

import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.order.service.OrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 6.12 OrderTimeoutTask 单元测试。
 * <p>H-9 修复验证：超时阈值仅在 Java 侧计算一次（now - timeoutMinutes）后传入 SQL，
 * 不再与 SQL 的 DATE_SUB 叠减导致超时时间减半。</p>
 * <p>审计修复（P0-1）验证：主键游标分页（id &gt; lastId ORDER BY id ASC）+
 * 最大批次数上限，整批被锁跳过/取消失败时不再死循环。</p>
 */
class OrderTimeoutTaskTest {

    private OrderMapper orderMapper;
    private OrderService orderService;
    private StringRedisTemplate stringRedisTemplate;
    private ValueOperations<String, String> valueOperations;
    private OrderTimeoutTask task;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        orderMapper = mock(OrderMapper.class);
        orderService = mock(OrderService.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);

        task = new OrderTimeoutTask();
        inject(task, "orderMapper", orderMapper);
        inject(task, "orderService", orderService);
        inject(task, "stringRedisTemplate", stringRedisTemplate);
        inject(task, "timeoutMinutes", 30);
    }

    @Test
    void cancelTimeoutOrders_thresholdSubtractedOnce() {
        // H-9 修复验证：传入 SQL 的阈值 = now - 30min（单次减法，允许秒级执行误差）
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt()))
                .thenReturn(Collections.emptyList());

        task.cancelTimeoutOrders();

        ArgumentCaptor<LocalDateTime> captor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(orderMapper).selectTimeoutUnpaidOrdersAfterId(captor.capture(), eq(0L), eq(100));
        LocalDateTime expected = LocalDateTime.now().minusMinutes(30);
        long driftSeconds = Math.abs(Duration.between(captor.getValue(), expected).getSeconds());
        assertTrue(driftSeconds < 5, "阈值应为 now-30min，实际偏差 " + driftSeconds + " 秒");
    }

    @Test
    void cancelTimeoutOrders_cancelsEachOrderViaSystemEntry() {
        Order o1 = new Order();
        o1.setId(1L);
        Order o2 = new Order();
        o2.setId(2L);
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt()))
                .thenReturn(Arrays.asList(o1, o2));
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);

        task.cancelTimeoutOrders();

        verify(orderService).cancelOrderBySystem(1L);
        verify(orderService).cancelOrderBySystem(2L);
    }

    @Test
    void cancelTimeoutOrders_lockTakenByOtherInstance_skips() {
        Order o1 = new Order();
        o1.setId(1L);
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt()))
                .thenReturn(Collections.singletonList(o1));
        // 其他实例已持有取消锁
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(false);

        task.cancelTimeoutOrders();

        verify(orderService, never()).cancelOrderBySystem(anyLong());
    }

    @Test
    void cancelTimeoutOrders_noTimeoutOrders_exitsImmediately() {
        // O-13 边界：无超时订单 → 不触发任何取消，直接退出
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt()))
                .thenReturn(Collections.emptyList());

        task.cancelTimeoutOrders();

        verify(orderService, never()).cancelOrderBySystem(anyLong());
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void cancelTimeoutOrders_cancelThrows_continuesNextOrder() {
        // 单条取消异常不中断后续订单（catch + log，继续处理）
        Order o1 = new Order();
        o1.setId(1L);
        Order o2 = new Order();
        o2.setId(2L);
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt()))
                .thenReturn(Arrays.asList(o1, o2));
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);
        doThrow(new RuntimeException("cancel failed")).when(orderService).cancelOrderBySystem(1L);

        assertDoesNotThrow(() -> task.cancelTimeoutOrders());

        verify(orderService).cancelOrderBySystem(2L);
    }

    @Test
    void cancelTimeoutOrders_setsCancelLockWithTtl() {
        Order o1 = new Order();
        o1.setId(1L);
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt()))
                .thenReturn(Collections.singletonList(o1));
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);

        task.cancelTimeoutOrders();

        // 取消锁 key 使用订单维度 + 120s TTL 防重复
        verify(valueOperations).setIfAbsent(
                org.mockito.ArgumentMatchers.contains("cancel:lock:"),
                eq("1"), eq(120L), eq(TimeUnit.SECONDS));
        verify(orderService).cancelOrderBySystem(1L);
    }

    // ==================== 审计修复（P0-1）：游标分页 ====================

    @Test
    void cancelTimeoutOrders_cursorAdvances_noInfiniteLoopWhenAllLocked() {
        // 回归原死循环：整批订单都被其他实例的取消锁跳过时，
        // 原实现反复拉取同一批"前 100 条"永不退出；现必须按 lastId 推进到下一批
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), eq(0L), eq(100)))
                .thenReturn(orders(1, 100));
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), eq(100L), eq(100)))
                .thenReturn(orders(101, 200));
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), eq(200L), eq(100)))
                .thenReturn(Collections.emptyList());
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(false);

        assertDoesNotThrow(() -> task.cancelTimeoutOrders());

        // 游标按上一批最大主键推进：0 → 100 → 200，第三批为空后退出
        verify(orderMapper).selectTimeoutUnpaidOrdersAfterId(any(), eq(0L), eq(100));
        verify(orderMapper).selectTimeoutUnpaidOrdersAfterId(any(), eq(100L), eq(100));
        verify(orderMapper).selectTimeoutUnpaidOrdersAfterId(any(), eq(200L), eq(100));
        verify(orderMapper, times(3)).selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt());
        verify(orderService, never()).cancelOrderBySystem(anyLong());
    }

    @Test
    void cancelTimeoutOrders_cursorAdvancesEvenWhenCancelFails() {
        // 取消失败（异常）的订单也不会让游标回退/卡住
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), eq(0L), eq(100)))
                .thenReturn(orders(1, 100));
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), eq(100L), eq(100)))
                .thenReturn(Collections.emptyList());
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);
        doThrow(new RuntimeException("db down")).when(orderService).cancelOrderBySystem(anyLong());

        assertDoesNotThrow(() -> task.cancelTimeoutOrders());

        verify(orderMapper).selectTimeoutUnpaidOrdersAfterId(any(), eq(100L), eq(100));
        verify(orderService, times(100)).cancelOrderBySystem(anyLong());
    }

    @Test
    void cancelTimeoutOrders_stopsAtMaxBatches() {
        // 每批都满 100 条且游标持续推进 → 最多扫描 MAX_BATCHES(50) 批后停止，剩余留给下一分钟任务
        when(orderMapper.selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt()))
                .thenAnswer(inv -> {
                    long lastId = inv.getArgument(1);
                    return orders(lastId + 1, lastId + 100);
                });
        when(valueOperations.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(false);

        assertDoesNotThrow(() -> task.cancelTimeoutOrders());

        verify(orderMapper, times(50)).selectTimeoutUnpaidOrdersAfterId(any(), anyLong(), anyInt());
    }

    // ==================== helpers ====================

    private static List<Order> orders(long from, long to) {
        List<Order> list = new ArrayList<>();
        for (long id = from; id <= to; id++) {
            Order o = new Order();
            o.setId(id);
            list.add(o);
        }
        return list;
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
