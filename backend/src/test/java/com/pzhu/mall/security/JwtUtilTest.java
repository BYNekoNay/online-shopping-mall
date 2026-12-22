package com.pzhu.mall.security;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JwtUtilTest {

    private final JwtUtil jwtUtil = new JwtUtil();

    public JwtUtilTest() throws Exception {
        var field = JwtUtil.class.getDeclaredField("secret");
        field.setAccessible(true);
        field.set(jwtUtil, "test-secret-key-for-unit-test-only-1234567890");
        var expireField = JwtUtil.class.getDeclaredField("expireSeconds");
        expireField.setAccessible(true);
        expireField.set(jwtUtil, 3600L);
        var keyField = JwtUtil.class.getDeclaredField("key");
        keyField.setAccessible(true);
        keyField.set(jwtUtil, io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                "test-secret-key-for-unit-test-only-1234567890".getBytes()));
    }

    @Test
    void generateAndParseToken_success() {
        String token = jwtUtil.generateToken(100L, 1);
        assertNotNull(token);
        assertFalse(token.isEmpty());

        var claims = jwtUtil.parseToken(token);
        assertEquals("100", claims.getSubject());
        assertEquals(1, claims.get("role", Integer.class));
    }

    @Test
    void parseToken_expired_returnsTrue() throws Exception {
        // #30：expire-seconds<=0 已改为回退默认时长（禁止误配签发永久/长时令牌），
        // 过期场景直接用已过期时间构造令牌验证解析逻辑。
        var keyField = JwtUtil.class.getDeclaredField("key");
        keyField.setAccessible(true);
        var key = io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                "test-secret-key-for-unit-test-only-1234567890".getBytes());
        long now = System.currentTimeMillis();
        String token = io.jsonwebtoken.Jwts.builder()
                .setSubject("100")
                .claim("role", 1)
                .setIssuedAt(new java.util.Date(now - 7_200_000L))
                .setExpiration(new java.util.Date(now - 3_600_000L))
                .signWith(key, io.jsonwebtoken.SignatureAlgorithm.HS256)
                .compact();

        assertTrue(jwtUtil.isExpired(token));
    }

    @Test
    void generateToken_accessLifetimeCappedAt30Minutes() {
        // #9：即使 yml 仍配置 7 天，新签发 access token 最长 30 分钟
        var claims = jwtUtil.parseToken(jwtUtil.generateToken(100L, 1));
        long lifetimeMs = claims.getExpiration().getTime() - claims.getIssuedAt().getTime();
        assertEquals(1800_000L, lifetimeMs);
    }

    @Test
    void isExpired_malformedToken_throwsIllegalArgument() {
        // M2 修复后：格式错误/签名无效的 token 不再视为"过期"，而是抛出异常让调用方区分
        assertThrows(IllegalArgumentException.class, () -> jwtUtil.isExpired("not-a-valid-token"));
    }
}
