package com.pzhu.mall.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * #9：refresh token 单次轮换、登出单条吊销、改密全链吊销与 Redis 故障降级单测。
 */
class RefreshTokenServiceTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private SetOperations<String, String> setOps;
    private RefreshTokenService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        setOps = mock(SetOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(redis.opsForSet()).thenReturn(setOps);
        service = new RefreshTokenService();
        inject("stringRedisTemplate", redis);
        inject("refreshExpireSeconds", 604800L);
    }

    private void inject(String name, Object value) throws Exception {
        Field f = RefreshTokenService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(service, value);
    }

    @Test
    void issue_storesOnlyHashWithTtlAndUserIndex() {
        String raw = service.issue(100L);

        assertNotNull(raw);
        String hash = RefreshTokenService.hash(raw);
        assertNotEquals(raw, hash);
        verify(valueOps).set(eq("mall:auth:refresh:" + hash), eq("100"), eq(604800L), eq(TimeUnit.SECONDS));
        verify(setOps).add("mall:auth:user-refresh:100", hash);
        verify(redis).expire("mall:auth:user-refresh:100", 604800L, TimeUnit.SECONDS);
    }

    @Test
    void consume_atomicGetAndDelete_returnsUserAndCleansIndex() {
        String raw = "raw-refresh-token";
        String hash = RefreshTokenService.hash(raw);
        when(valueOps.getAndDelete("mall:auth:refresh:" + hash)).thenReturn("100");

        assertEquals(100L, service.consume(raw));
        verify(setOps).remove("mall:auth:user-refresh:100", hash);
    }

    @Test
    void consume_reusedToken_returnsNull() {
        String raw = "used-token";
        String hash = RefreshTokenService.hash(raw);
        when(valueOps.getAndDelete("mall:auth:refresh:" + hash)).thenReturn(null);

        assertNull(service.consume(raw));
        verify(setOps, never()).remove(anyString(), any());
    }

    @Test
    void consume_blankOrRedisFailure_returnsNullWithoutThrowing() {
        assertNull(service.consume(" "));
        assertNull(service.consume(null));

        when(valueOps.getAndDelete(anyString())).thenThrow(new RuntimeException("redis down"));
        assertNull(service.consume("raw-token"));
    }

    @Test
    void revoke_deletesTokenAndIndexEntry() {
        String raw = "logout-token";
        String hash = RefreshTokenService.hash(raw);
        when(valueOps.get("mall:auth:refresh:" + hash)).thenReturn("100");

        service.revoke(raw);

        verify(redis).delete("mall:auth:refresh:" + hash);
        verify(setOps).remove("mall:auth:user-refresh:100", hash);
    }

    @Test
    void revokeAllForUser_deletesEveryTokenHashAndIndex() {
        when(setOps.members("mall:auth:user-refresh:100")).thenReturn(Set.of("h1", "h2"));

        service.revokeAllForUser(100L);

        verify(redis).delete("mall:auth:refresh:h1");
        verify(redis).delete("mall:auth:refresh:h2");
        verify(redis).delete("mall:auth:user-refresh:100");
    }
}