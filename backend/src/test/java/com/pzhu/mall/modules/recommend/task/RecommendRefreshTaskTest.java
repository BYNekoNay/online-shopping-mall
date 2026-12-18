package com.pzhu.mall.modules.recommend.task;

import com.pzhu.mall.modules.recommend.service.RecommendCalculateService;
import com.pzhu.mall.modules.recommend.service.RecommendService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * RecommendRefreshTask 单元测试（E-1 覆盖率补测：recommend.task 0% → ≥80%）。
 */
class RecommendRefreshTaskTest {

    private RecommendCalculateService recommendCalculateService;
    private RecommendService recommendService;
    private StringRedisTemplate stringRedisTemplate;
    private com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper userBehaviorMapper;
    private org.redisson.api.RedissonClient redissonClient;
    private org.redisson.api.RLock lock;
    private RecommendRefreshTask task;

    @org.junit.jupiter.api.BeforeAll
    static void initTableInfo() {
        // collectActiveUserIds 使用 LambdaQueryWrapper(UserBehavior::getId...)，需要 TableInfo 缓存；
        // 单独运行本类时没有其他测试类预先初始化，会导致查询构造抛异常（表现为任务提前返回）
        if (com.baomidou.mybatisplus.core.metadata.TableInfoHelper.getTableInfos().stream()
                .noneMatch(t -> t.getEntityType() == com.pzhu.mall.modules.behavior.entity.UserBehavior.class)) {
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                    new org.apache.ibatis.builder.MapperBuilderAssistant(
                            new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                    com.pzhu.mall.modules.behavior.entity.UserBehavior.class);
        }
    }

    @BeforeEach
    void setUp() throws InterruptedException {
        recommendCalculateService = mock(RecommendCalculateService.class);
        recommendService = mock(RecommendService.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        userBehaviorMapper = mock(com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper.class);
        redissonClient = mock(org.redisson.api.RedissonClient.class);
        lock = mock(org.redisson.api.RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(java.util.concurrent.TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        task = new RecommendRefreshTask(recommendCalculateService, recommendService,
                stringRedisTemplate, userBehaviorMapper, redissonClient);
    }

    private static org.springframework.data.redis.core.Cursor<String> cursorOf(String... values) {
        org.springframework.data.redis.core.Cursor<String> cursor = mock(org.springframework.data.redis.core.Cursor.class);
        java.util.List<String> list = java.util.Arrays.asList(values);
        java.util.Iterator<String> it = list.iterator();
        when(cursor.hasNext()).thenAnswer(inv -> it.hasNext());
        when(cursor.next()).thenAnswer(inv -> it.next());
        return cursor;
    }

    @Test
    void refresh_success_evictsUserCaches() {
        // RR-01：全量重算成功 → SCAN 游标遍历并清理用户推荐缓存（排除 similar/hot）
        org.springframework.data.redis.core.Cursor<String> cursor = cursorOf(
                "mall:recommend:1", "mall:recommend:2", "mall:recommend:similar:5", "mall:recommend:hot:products");
        when(stringRedisTemplate.scan(any(org.springframework.data.redis.core.ScanOptions.class)))
                .thenReturn(cursor);
        // 审计修复（P2）：改为 SCAN 迭代中每 300 个键分批 unlink（Redis 4+ 异步释放，不阻塞主线程）
        when(stringRedisTemplate.unlink(anyCollection())).thenReturn(2L);
        when(stringRedisTemplate.delete(anyCollection())).thenReturn(2L);

        task.refresh();

        verify(recommendCalculateService).calculateForAll();
        verify(recommendService).cacheHotProducts();
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.Collection<String>> captor =
                org.mockito.ArgumentCaptor.forClass(java.util.Collection.class);
        verify(stringRedisTemplate).unlink(captor.capture());
        assertEquals(2, captor.getValue().size());
        assertFalse(captor.getValue().contains("mall:recommend:similar:5"));
        assertFalse(captor.getValue().contains("mall:recommend:hot:products"));
    }

    @Test
    void refresh_noKeys_skipsDelete() {
        // RR-02：无缓存键 → 跳过清理
        org.springframework.data.redis.core.Cursor<String> emptyCursor = cursorOf();
        when(stringRedisTemplate.scan(any(org.springframework.data.redis.core.ScanOptions.class)))
                .thenReturn(emptyCursor);

        task.refresh();

        verify(stringRedisTemplate, never()).delete(anyCollection());
    }

    @Test
    void refresh_calculateError_swallowed() {
        // RR-03：计算异常 → 吞掉，不抛（定时任务不中断）
        doThrow(new RuntimeException("calc boom")).when(recommendCalculateService).calculateForAll();

        task.refresh(); // 不抛异常即通过

        verify(recommendService, never()).cacheHotProducts();
    }

    @Test
    void refresh_keysScanError_swallowed() {
        // RR-04：scan 扫描异常 → 吞掉（缓存 24h 自动过期可接受）
        when(stringRedisTemplate.scan(any(org.springframework.data.redis.core.ScanOptions.class)))
                .thenThrow(new RuntimeException("redis boom"));

        task.refresh();

        // 主链路已完成
        verify(recommendCalculateService).calculateForAll();
    }

    // ==================== F-4 增量刷新 ====================

    private static com.pzhu.mall.modules.behavior.entity.UserBehavior behavior(Long userId) {
        com.pzhu.mall.modules.behavior.entity.UserBehavior b =
                new com.pzhu.mall.modules.behavior.entity.UserBehavior();
        b.setUserId(userId);
        b.setBehaviorType(1);
        return b;
    }

    @Test
    void refreshIncremental_activeUsers_recalculated() {
        // RI-01：24h 内活跃用户 → 一次性批量重算（去重），不再逐用户调用 calculateForUser
        when(userBehaviorMapper.selectList(any()))
                .thenReturn(List.of(behavior(1L), behavior(1L), behavior(2L)));

        task.refreshIncremental();

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Set<Long>> captor = org.mockito.ArgumentCaptor.forClass(Set.class);
        verify(recommendCalculateService).calculateForUsers(captor.capture());
        assertEquals(Set.of(1L, 2L), captor.getValue());
        // 审计修复（P1-2）：不再逐用户重复全表扫描
        verify(recommendCalculateService, never()).calculateForUser(anyLong());
        verify(recommendService).evictUserRecommendCache(1L);
        verify(recommendService).evictUserRecommendCache(2L);
    }

    @Test
    void refreshIncremental_noUsers_skips() {
        // RI-02：无活跃用户 → 跳过
        when(userBehaviorMapper.selectList(any())).thenReturn(java.util.Collections.emptyList());

        task.refreshIncremental();

        verify(recommendCalculateService, never()).calculateForUsers(anySet());
        verify(recommendCalculateService, never()).calculateForUser(anyLong());
    }

    @Test
    void refreshIncremental_batchError_swallowed() {
        // RI-03：批量重算整体异常 → 吞掉不抛（定时任务不中断，全量任务次日兜底）
        when(userBehaviorMapper.selectList(any()))
                .thenReturn(List.of(behavior(1L), behavior(2L)));
        doThrow(new RuntimeException("calc boom")).when(recommendCalculateService).calculateForUsers(anySet());

        assertDoesNotThrow(() -> task.refreshIncremental());

        verify(recommendService, never()).evictUserRecommendCache(anyLong());
    }

    @Test
    void refreshIncremental_evictError_continuesOtherUsers() {
        // RI-04：单个用户缓存清理失败不阻断其他用户
        when(userBehaviorMapper.selectList(any()))
                .thenReturn(List.of(behavior(1L), behavior(2L)));
        doThrow(new RuntimeException("evict boom")).when(recommendService).evictUserRecommendCache(1L);

        assertDoesNotThrow(() -> task.refreshIncremental());

        verify(recommendService).evictUserRecommendCache(2L);
    }
}
