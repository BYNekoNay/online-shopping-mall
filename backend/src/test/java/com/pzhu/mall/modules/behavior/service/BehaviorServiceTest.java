package com.pzhu.mall.modules.behavior.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.behavior.dto.PageViewDTO;
import com.pzhu.mall.modules.behavior.dto.RecommendClickDTO;
import com.pzhu.mall.modules.behavior.dto.RecommendExposureDTO;
import com.pzhu.mall.modules.behavior.entity.PageViewLog;
import com.pzhu.mall.modules.behavior.entity.RecommendExposureLog;
import com.pzhu.mall.modules.behavior.entity.UserBehavior;
import com.pzhu.mall.modules.behavior.mapper.PageViewLogMapper;
import com.pzhu.mall.modules.behavior.mapper.RecommendExposureLogMapper;
import com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper;
import com.pzhu.mall.security.LoginUserContext;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * BehaviorService 单元测试。
 * <p>覆盖 M-26（页面进入 userId 只取登录态）与 M-27（页面离开归属校验 + 停留时长封顶）。
 * 纯 Mockito，不启动 Spring 上下文。</p>
 */
class BehaviorServiceTest {

    private UserBehaviorMapper userBehaviorMapper;
    private PageViewLogMapper pageViewLogMapper;
    private RecommendExposureLogMapper recommendExposureLogMapper;
    private BehaviorService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, UserBehavior.class);
        TableInfoHelper.initTableInfo(assistant, RecommendExposureLog.class);
    }

    @BeforeEach
    void setUp() {
        userBehaviorMapper = mock(UserBehaviorMapper.class);
        pageViewLogMapper = mock(PageViewLogMapper.class);
        recommendExposureLogMapper = mock(RecommendExposureLogMapper.class);
        service = new BehaviorService();
        inject(service, "userBehaviorMapper", userBehaviorMapper);
        inject(service, "pageViewLogMapper", pageViewLogMapper);
        inject(service, "recommendExposureLogMapper", recommendExposureLogMapper);
    }

    @AfterEach
    void tearDown() {
        LoginUserContext.clear();
    }

    // ==================== M-26 页面进入 userId 取登录态 ====================

    @Test
    void recordPageEnter_usesLoginUserNotDto() {
        // M-26 修复验证：即使前端伪造 dto.userId=999，也以登录态 100L 入库
        LoginUserContext.set(100L, 1);
        PageViewDTO dto = new PageViewDTO();
        dto.setUserId(999L);
        dto.setSessionId("sess-1");
        dto.setPagePath("/product/10");

        service.recordPageEnter(dto);

        ArgumentCaptor<PageViewLog> captor = ArgumentCaptor.forClass(PageViewLog.class);
        verify(pageViewLogMapper).insert(captor.capture());
        assertEquals(100L, captor.getValue().getUserId());
        assertEquals("/product/10", captor.getValue().getPagePath());
    }

    @Test
    void recordPageEnter_anonymousNotStored() {
        // 安全修复：未登录访客不落库（防止匿名请求无限写入 page_view_log 刷库），直接返回 null
        PageViewDTO dto = new PageViewDTO();
        dto.setUserId(999L);
        dto.setPagePath("/home");

        assertNull(service.recordPageEnter(dto));
        verify(pageViewLogMapper, never()).insert(any());
    }

    // ==================== M-27 页面离开归属校验 + 时长封顶 ====================

    @Test
    void recordPageLeave_owner_updates() {
        LoginUserContext.set(100L, 1);
        PageViewLog existing = new PageViewLog();
        existing.setId(1L);
        existing.setUserId(100L);
        when(pageViewLogMapper.selectById(1L)).thenReturn(existing);

        assertDoesNotThrow(() -> service.recordPageLeave(1L, 120));

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<PageViewLog>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class);
        verify(pageViewLogMapper).update(org.mockito.ArgumentMatchers.isNull(), captor.capture());
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(120));
        assertTrue(captor.getValue().getParamNameValuePairs().values().stream()
                .anyMatch(v -> v instanceof java.time.LocalDateTime));
    }

    @Test
    void recordPageLeave_otherUsersLog_throwsForbidden() {
        // M-27 修复验证：登录用户 100L 不能回填他人（999L）的页面日志
        LoginUserContext.set(100L, 1);
        PageViewLog existing = new PageViewLog();
        existing.setId(1L);
        existing.setUserId(999L);
        when(pageViewLogMapper.selectById(1L)).thenReturn(existing);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.recordPageLeave(1L, 120));
        assertEquals(ErrorCode.FORBIDDEN.getCode(), ex.getCode());
        verify(pageViewLogMapper, never()).updateById(any());
    }

    @Test
    void recordPageLeave_anonymousUpdatingOwnedLog_throwsForbidden() {
        // 未登录调用者不能回填带 userId 的日志
        PageViewLog existing = new PageViewLog();
        existing.setId(1L);
        existing.setUserId(999L);
        when(pageViewLogMapper.selectById(1L)).thenReturn(existing);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.recordPageLeave(1L, 120));
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getCode());
    }

    @Test
    void recordPageLeave_anonymousLog_rejectedForAnonymous() {
        // 第8批：leave 必须登录，匿名调用（即便历史日志 userId=null）一律拒绝
        PageViewLog existing = new PageViewLog();
        existing.setId(1L);
        existing.setUserId(null);
        when(pageViewLogMapper.selectById(1L)).thenReturn(existing);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.recordPageLeave(1L, 30));
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getCode());
        verify(pageViewLogMapper, never()).updateById(any());
    }

    @Test
    void recordPageLeave_anonymousLog_rejectedForLoggedInUser() {
        // 已登录用户也不能改写 user_id IS NULL 的历史匿名记录
        LoginUserContext.set(100L, 1);
        PageViewLog existing = new PageViewLog();
        existing.setId(1L);
        existing.setUserId(null);
        when(pageViewLogMapper.selectById(1L)).thenReturn(existing);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.recordPageLeave(1L, 30));
        assertEquals(ErrorCode.FORBIDDEN.getCode(), ex.getCode());
        verify(pageViewLogMapper, never()).updateById(any());
    }

    @Test
    void recordPageLeave_capsExcessiveDuration() {
        // M-27 修复验证：超过 24h 的停留时长封顶为 86400 秒
        LoginUserContext.set(100L, 1);
        PageViewLog existing = new PageViewLog();
        existing.setId(1L);
        existing.setUserId(100L);
        when(pageViewLogMapper.selectById(1L)).thenReturn(existing);

        service.recordPageLeave(1L, Integer.MAX_VALUE);

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<PageViewLog>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class);
        verify(pageViewLogMapper).update(org.mockito.ArgumentMatchers.isNull(), captor.capture());
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(86400));
    }

    @Test
    void recordPageLeave_negativeDuration_clampedToZero() {
        LoginUserContext.set(100L, 1);
        PageViewLog existing = new PageViewLog();
        existing.setId(1L);
        existing.setUserId(100L);
        when(pageViewLogMapper.selectById(1L)).thenReturn(existing);

        service.recordPageLeave(1L, -50);

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<PageViewLog>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class);
        verify(pageViewLogMapper).update(org.mockito.ArgumentMatchers.isNull(), captor.capture());
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(0));
    }

    @Test
    void recordPageLeave_logNotFound_noop() {
        LoginUserContext.set(100L, 1);
        when(pageViewLogMapper.selectById(1L)).thenReturn(null);
        assertDoesNotThrow(() -> service.recordPageLeave(1L, 120));
        verify(pageViewLogMapper, never()).updateById(any());
    }

    // ==================== BE-02 曝光/点击落库 ====================

    @Test
    void recordRecommendExposure_persistsPerProduct_clickedZero() {
        // BE-02 修复验证：曝光逐商品落库（clicked=0），供 CTR 统计
        RecommendExposureDTO dto = new RecommendExposureDTO();
        dto.setUserId(100L);
        dto.setSource("home-guess");
        dto.setProductIds(List.of(10L, 20L, 30L));

        service.recordRecommendExposure(dto);

        ArgumentCaptor<RecommendExposureLog> captor = ArgumentCaptor.forClass(RecommendExposureLog.class);
        verify(recommendExposureLogMapper, times(3)).insert(captor.capture());
        assertEquals(3, captor.getAllValues().size());
        assertEquals(0, captor.getAllValues().get(0).getClicked());
        assertEquals(10L, captor.getAllValues().get(0).getProductId());
        assertEquals("home-guess", captor.getAllValues().get(0).getSource());
        assertEquals(100L, captor.getAllValues().get(0).getUserId());
    }

    @Test
    void recordRecommendClick_marksLatestExposureClicked() {
        // 审计修复（P1-16）：点击回标必须命中"最新一条"曝光记录，
        // 原实现 `UPDATE ... WHERE clicked=0 LIMIT 1`（无 ORDER BY）更新的是任意一条。
        RecommendClickDTO dto = new RecommendClickDTO();
        dto.setUserId(100L);
        dto.setSource("home-guess");
        dto.setProductId(10L);
        dto.setPosition(1);

        RecommendExposureLog latest = new RecommendExposureLog();
        latest.setId(7L);
        latest.setUserId(100L);
        latest.setSource("home-guess");
        latest.setProductId(10L);
        latest.setClicked(0);
        when(recommendExposureLogMapper.selectOne(any())).thenReturn(latest);
        when(recommendExposureLogMapper.update(any(), any())).thenReturn(1);

        service.recordRecommendClick(dto);

        // 先查最新一条（ORDER BY create_time DESC LIMIT 1）
        verify(recommendExposureLogMapper).selectOne(any());
        // 再按主键原子更新
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(recommendExposureLogMapper).update(any(), captor.capture());
        // 先取 SQL 片段触发参数物化（MP 的 paramNameValuePairs 为惰性填充）
        captor.getValue().getSqlSegment();
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(7L),
                "必须按最新曝光记录主键 id=7 更新");
        verify(recommendExposureLogMapper, never()).insert(any());
    }

    @Test
    void recordRecommendClick_noExposure_insertsClicked() {
        // BE-02 修复验证：无曝光记录时插入 clicked=1
        RecommendClickDTO dto = new RecommendClickDTO();
        dto.setUserId(100L);
        dto.setSource("product-similar");
        dto.setProductId(10L);
        dto.setPosition(2);
        when(recommendExposureLogMapper.selectOne(any())).thenReturn(null);
        when(recommendExposureLogMapper.update(any(), any())).thenReturn(0);

        service.recordRecommendClick(dto);

        ArgumentCaptor<RecommendExposureLog> captor = ArgumentCaptor.forClass(RecommendExposureLog.class);
        verify(recommendExposureLogMapper).insert(captor.capture());
        assertEquals(1, captor.getValue().getClicked());
        assertEquals(10L, captor.getValue().getProductId());
    }

    // ==================== 审计修复 P1-16：曝光埋点限流与入参校验 ====================

    @Test
    void recordRecommendExposure_tooManyProducts_throws() {
        // 审计修复（P1-16）：单次曝光商品数超过 50 拒绝，防止超大报文刷库
        RecommendExposureDTO dto = new RecommendExposureDTO();
        dto.setUserId(null); // 匿名上报不触发限流
        dto.setSource("home-guess");
        List<Long> ids = new java.util.ArrayList<>();
        for (long i = 1; i <= 51; i++) {
            ids.add(i);
        }
        dto.setProductIds(ids);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.recordRecommendExposure(dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(recommendExposureLogMapper, never()).insert(any());
    }

    @Test
    void recordRecommendExposure_sourceTooLong_throws() {
        // 审计修复（P1-16）：source 超过 32 字符拒绝（recommend_exposure_log.source 列宽）
        RecommendExposureDTO dto = new RecommendExposureDTO();
        dto.setUserId(null);
        dto.setSource("a".repeat(33));
        dto.setProductIds(List.of(10L));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.recordRecommendExposure(dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(recommendExposureLogMapper, never()).insert(any());
    }

    @Test
    void recordRecommendExposure_rateLimited_dropsExposure() {
        // 审计修复（P1-16）：曝光埋点纳入频率限制，超限直接丢弃
        org.springframework.data.redis.core.StringRedisTemplate redis =
                mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        inject(service, "stringRedisTemplate", redis);
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class), any(), any()))
                .thenReturn(301L);

        RecommendExposureDTO dto = new RecommendExposureDTO();
        dto.setUserId(100L);
        dto.setSource("home-guess");
        dto.setProductIds(List.of(10L, 20L));

        service.recordRecommendExposure(dto);

        verify(recommendExposureLogMapper, never()).insert(any());
    }

    // ==================== F-18：收藏去重 ====================

    @Test
    void record_favorite_firstTime_insertsWithWeight3() {
        when(userBehaviorMapper.selectCount(any())).thenReturn(0L);

        boolean recorded = service.record(100L, 10L, 2);

        assertTrue(recorded);
        ArgumentCaptor<UserBehavior> captor = ArgumentCaptor.forClass(UserBehavior.class);
        verify(userBehaviorMapper).insert(captor.capture());
        assertEquals(2, captor.getValue().getBehaviorType());
        assertEquals(new java.math.BigDecimal("3.00"), captor.getValue().getBehaviorWeight());
    }

    @Test
    void record_favorite_alreadyFavorited_skipsInsert() {
        when(userBehaviorMapper.selectCount(any())).thenReturn(1L);

        boolean recorded = service.record(100L, 10L, 2);

        assertFalse(recorded);
        verify(userBehaviorMapper, never()).insert(any());
    }

    @Test
    void record_favorite_concurrentDuplicateKey_treatedAsAlreadyFavorited() {
        // F-18：两请求同时通过 count 检查时后插入者撞 uk_user_favorite 唯一键，
        // 必须按已收藏返回 false，不得 500 或产生重复收藏行
        when(userBehaviorMapper.selectCount(any())).thenReturn(0L);
        when(userBehaviorMapper.insert(any()))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("uk_user_favorite"));

        boolean recorded = service.record(100L, 10L, 2);

        assertFalse(recorded);
    }

    @Test
    void record_browse_duplicateKey_propagates() {
        // 非收藏行为不参与唯一约束，撞键属异常情况照常抛出（不吞错）
        when(userBehaviorMapper.insert(any()))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("other"));

        assertThrows(org.springframework.dao.DuplicateKeyException.class,
                () -> service.record(100L, 10L, 1));
    }

    @Test
    void record_rateLimit_usesAtomicLuaScript() {
        // 审计修复（P1-16）：限流计数必须用 Lua 原子 INCR + EXPIRE，
        // 原实现 INCR 后再单独 EXPIRE，两步之间崩溃会导致计数键永不过期（用户被永久限流）
        org.springframework.data.redis.core.StringRedisTemplate redis =
                mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        inject(service, "stringRedisTemplate", redis);
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class), any(), any()))
                .thenReturn(1L);

        service.record(100L, 10L, 1);

        verify(redis).execute(any(org.springframework.data.redis.core.script.RedisScript.class), any(), any());
        verify(redis, never()).opsForValue();
        // 未超限 → 行为正常入库
        verify(userBehaviorMapper).insert(any());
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
