package com.pzhu.mall.security;

import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Date;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 第10批 P1 / 第11批 P1 验证：JWT 黑名单吊销与改密时间拒绝逻辑。
 */
class TokenBlacklistServiceTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> valueOps;
    private JwtUtil jwtUtil;
    private TokenBlacklistService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        jwtUtil = mock(JwtUtil.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        service = new TokenBlacklistService();
        inject("stringRedisTemplate", redis);
        inject("jwtUtil", jwtUtil);
    }

    private void inject(String fieldName, Object value) throws Exception {
        var field = TokenBlacklistService.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(service, value);
    }

    private Claims claimsExpiringIn(long millis) {
        Claims claims = mock(Claims.class);
        when(claims.getExpiration()).thenReturn(new Date(System.currentTimeMillis() + millis));
        return claims;
    }

    @Test
    void revoke_validToken_setsBlacklistKeyWithRemainingTtl() {
        Claims claims = claimsExpiringIn(3_600_000L);
        when(jwtUtil.parseToken("tok-1")).thenReturn(claims);

        service.revoke("tok-1");

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Long> ttl = ArgumentCaptor.forClass(Long.class);
        verify(valueOps).set(key.capture(), eq("1"), ttl.capture(), eq(TimeUnit.SECONDS));
        assertTrue(key.getValue().startsWith("mall:auth:blacklist:"));
        // SHA-256 十六进制摘要为 64 字符
        assertEquals(64, key.getValue().substring("mall:auth:blacklist:".length()).length());
        assertTrue(ttl.getValue() > 3500 && ttl.getValue() <= 3600);
    }

    @Test
    void revoke_sameTokenSameKey_differentTokenDifferentKey() {
        Claims claims = claimsExpiringIn(60_000L);
        when(jwtUtil.parseToken(anyString())).thenReturn(claims);

        service.revoke("tok-a");
        service.revoke("tok-a");
        service.revoke("tok-b");

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(valueOps, times(3)).set(keys.capture(), eq("1"), anyLong(), eq(TimeUnit.SECONDS));
        assertEquals(keys.getAllValues().get(0), keys.getAllValues().get(1));
        assertNotEquals(keys.getAllValues().get(0), keys.getAllValues().get(2));
    }

    @Test
    void revoke_expiredToken_doesNotSet() {
        Claims claims = claimsExpiringIn(-1000L);
        when(jwtUtil.parseToken("tok-old")).thenReturn(claims);

        service.revoke("tok-old");

        verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void revoke_nullOrBlankToken_doesNotSet() {
        service.revoke(null);
        service.revoke("  ");

        verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void revoke_parseFailure_swallowed() {
        when(jwtUtil.parseToken("bad")).thenThrow(new IllegalArgumentException("Invalid JWT token"));

        assertDoesNotThrow(() -> service.revoke("bad"));
        verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void markPasswordChanged_storesSecondTruncatedTimestamp() {
        service.markPasswordChanged(42L);

        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq("mall:auth:pwd_changed:42"), value.capture(), anyLong(), eq(TimeUnit.SECONDS));
        long stored = Long.parseLong(value.getValue());
        // 与 JWT iat 整秒精度对齐：毫秒位必须为 0（384458d 同秒重登误拒修复）
        assertEquals(0L, stored % 1000L);
        assertTrue(Math.abs(System.currentTimeMillis() - stored) < 5000L);
    }

    @Test
    void markPasswordChanged_nullUser_doesNotSet() {
        service.markPasswordChanged(null);

        verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void isIssuedBeforePasswordChange_tokenIssuedSameSecondAsChange_notRejected() {
        long changedAtMs = (System.currentTimeMillis() / 1000L) * 1000L;
        when(valueOps.get("mall:auth:pwd_changed:7")).thenReturn(String.valueOf(changedAtMs));

        // 改密同秒内重新登录的新令牌（iat 为同一整秒）不得被误判为旧令牌
        assertFalse(service.isIssuedBeforePasswordChange(7L, new Date(changedAtMs)));
    }

    @Test
    void isIssuedBeforePasswordChange_tokenIssuedBeforeChange_rejected() {
        long changedAtMs = (System.currentTimeMillis() / 1000L) * 1000L;
        when(valueOps.get("mall:auth:pwd_changed:7")).thenReturn(String.valueOf(changedAtMs));

        assertTrue(service.isIssuedBeforePasswordChange(7L, new Date(changedAtMs - 60_000L)));
    }

    @Test
    void isIssuedBeforePasswordChange_legacyMillisecondValue_stillComparedBySecond() {
        long changedAtMs = (System.currentTimeMillis() / 1000L) * 1000L + 456L;
        when(valueOps.get("mall:auth:pwd_changed:7")).thenReturn(String.valueOf(changedAtMs));

        assertFalse(service.isIssuedBeforePasswordChange(7L, new Date(changedAtMs - 456L)));
    }

    @Test
    void isIssuedBeforePasswordChange_noRecordOrRedisDown_returnsFalse() {
        when(valueOps.get("mall:auth:pwd_changed:7")).thenReturn(null);
        assertFalse(service.isIssuedBeforePasswordChange(7L, new Date()));

        when(valueOps.get("mall:auth:pwd_changed:7"))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        assertFalse(service.isIssuedBeforePasswordChange(7L, new Date()));
    }

    @Test
    void isRevoked_reflectsRedisKeyPresence() {
        when(redis.hasKey(anyString())).thenReturn(Boolean.TRUE);
        assertTrue(service.isRevoked("tok-1"));

        when(redis.hasKey(anyString())).thenReturn(Boolean.FALSE);
        assertFalse(service.isRevoked("tok-1"));
    }

    @Test
    void isRevoked_redisDown_degradesToFalse() {
        when(redis.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));

        assertFalse(service.isRevoked("tok-1"));
    }

    @Test
    void isRevoked_nullToken_returnsFalseWithoutRedis() {
        assertFalse(service.isRevoked(null));
        verify(redis, never()).hasKey(anyString());
    }
}
