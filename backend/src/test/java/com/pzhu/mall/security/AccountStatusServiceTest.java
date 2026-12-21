package com.pzhu.mall.security;

import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * H-2 修复验证：AccountStatusService 账号状态检查与缓存逻辑。
 */
class AccountStatusServiceTest {

    private UserMapper userMapper;
    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private AccountStatusService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        userMapper = mock(UserMapper.class);
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        service = new AccountStatusService();
        inject("userMapper", userMapper);
        inject("stringRedisTemplate", redis);
    }

    private void inject(String fieldName, Object value) throws Exception {
        var field = AccountStatusService.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(service, value);
    }

    private static User user(Long id, int status) {
        User u = new User();
        u.setId(id);
        u.setStatus(status);
        return u;
    }

    @Test
    void isActive_cacheHitActive_returnsTrueWithoutDb() {
        when(valueOps.get(anyString())).thenReturn("1");
        assertTrue(service.isActive(1L));
        verify(userMapper, never()).selectById(anyLong());
    }

    @Test
    void isActive_cacheHitDisabled_returnsFalseWithoutDb() {
        when(valueOps.get(anyString())).thenReturn("0");
        assertFalse(service.isActive(1L));
        verify(userMapper, never()).selectById(anyLong());
    }

    @Test
    void isActive_cacheMiss_dbActive_cachesAndReturnsTrue() {
        when(valueOps.get(anyString())).thenReturn(null);
        when(userMapper.selectById(1L)).thenReturn(user(1L, 1));

        assertTrue(service.isActive(1L));
        verify(valueOps).set(anyString(), eq("1"), anyLong(), any(TimeUnit.class));
    }

    @Test
    void isActive_cacheMiss_dbDisabled_cachesAndReturnsFalse() {
        when(valueOps.get(anyString())).thenReturn(null);
        when(userMapper.selectById(1L)).thenReturn(user(1L, 0));

        assertFalse(service.isActive(1L));
        verify(valueOps).set(anyString(), eq("0"), anyLong(), any(TimeUnit.class));
    }

    @Test
    void isActive_cacheMiss_userNotFound_returnsFalse() {
        when(valueOps.get(anyString())).thenReturn(null);
        when(userMapper.selectById(1L)).thenReturn(null);

        assertFalse(service.isActive(1L));
    }

    @Test
    void isActive_nullUserId_returnsFalse() {
        assertFalse(service.isActive(null));
        verify(userMapper, never()).selectById(anyLong());
    }

    @Test
    void isActive_redisDown_fallsBackToDb() {
        // Redis 读异常时降级查库，功能正确性优先
        when(valueOps.get(anyString()))
                .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("redis down"));
        when(userMapper.selectById(1L)).thenReturn(user(1L, 1));

        assertTrue(service.isActive(1L));
    }

    @Test
    void evict_deletesCacheKey() {
        service.evict(1L);
        verify(redis).delete(anyString());
    }

    // ==================== getActiveRole（角色实时校验） ====================

    private static User userWithRole(Long id, int status, Integer role) {
        User u = user(id, status);
        u.setRole(role);
        return u;
    }

    @Test
    void getActiveRole_cacheHitWithRole_returnsRoleWithoutDb() {
        when(valueOps.get(anyString())).thenReturn("1:2");
        assertEquals(2, service.getActiveRole(1L));
        verify(userMapper, never()).selectById(anyLong());
    }

    @Test
    void getActiveRole_cacheHitDisabled_returnsNull() {
        when(valueOps.get(anyString())).thenReturn("0");
        assertNull(service.getActiveRole(1L));
        verify(userMapper, never()).selectById(anyLong());
    }

    @Test
    void getActiveRole_legacyCacheWithoutRole_fallsBackToDb() {
        // 旧格式 "1" 只有状态没有角色 → 回源查库取角色并回填新格式
        when(valueOps.get(anyString())).thenReturn("1");
        when(userMapper.selectById(1L)).thenReturn(userWithRole(1L, 1, 3));

        assertEquals(3, service.getActiveRole(1L));
        verify(valueOps).set(anyString(), eq("1:3"), anyLong(), any(TimeUnit.class));
    }

    @Test
    void getActiveRole_cacheMiss_dbActive_cachesRoleAndReturns() {
        when(valueOps.get(anyString())).thenReturn(null);
        when(userMapper.selectById(1L)).thenReturn(userWithRole(1L, 1, 2));

        assertEquals(2, service.getActiveRole(1L));
        verify(valueOps).set(anyString(), eq("1:2"), anyLong(), any(TimeUnit.class));
    }

    @Test
    void getActiveRole_dbDisabled_returnsNull() {
        when(valueOps.get(anyString())).thenReturn(null);
        when(userMapper.selectById(1L)).thenReturn(userWithRole(1L, 0, 3));

        assertNull(service.getActiveRole(1L));
    }

    @Test
    void getActiveRole_userNotFound_returnsNull() {
        when(valueOps.get(anyString())).thenReturn(null);
        when(userMapper.selectById(1L)).thenReturn(null);

        assertNull(service.getActiveRole(1L));
    }

    @Test
    void getActiveRole_nullUserId_returnsNull() {
        assertNull(service.getActiveRole(null));
        verify(userMapper, never()).selectById(anyLong());
    }
}
