package com.pzhu.mall.security;

import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.security.Key;
import java.util.Date;

@Component
public class JwtUtil {

    @Value("${jwt.secret}")
    private String secret;

    @Value("${jwt.expire-seconds}")
    private long expireSeconds;

    /*
     * #9：access token 有效期硬上限（默认 30 分钟），无需修改 application.yml 红线文件即可缩短故障窗口。
     * 最终有效期为 min(expire-seconds, accessExpireSeconds)；生产 expire-seconds=7天 → 实际 30 分钟。
     * 存量 7 天旧令牌过渡策略：自然过期（最长 7 天），新登录/刷新签发的均为 30 分钟短令牌。
     */
    @Value("${jwt.access-expire-seconds:1800}")
    private long accessExpireSeconds = 1800L;

    private Key key;

    @PostConstruct
    public void init() {
        // DM_DEFAULT_ENCODING 修复：显式 UTF-8，避免依赖平台默认编码导致不同环境密钥不一致
        byte[] keyBytes = secret.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalArgumentException(
                    "JWT secret must be at least 256 bits (32 bytes), current: " + keyBytes.length + " bytes");
        }
        this.key = Keys.hmacShaKeyFor(keyBytes);
    }

    public String generateToken(Long userId, int role) {
        long now = System.currentTimeMillis();
        // #30 #9：access-expire-seconds 误配 <=0 时回退默认 1800 秒，禁止回退到 7 天
        long accessTtl = accessExpireSeconds > 0 ? accessExpireSeconds : 1800L;
        long ttl = expireSeconds > 0 ? Math.min(expireSeconds, accessTtl) : accessTtl;
        return Jwts.builder()
                .setSubject(String.valueOf(userId))
                .claim("role", role)
                .setIssuedAt(new Date(now))
                .setExpiration(new Date(now + ttl * 1000))
                .signWith(key, SignatureAlgorithm.HS256)
                .compact();
    }

    public Claims parseToken(String token) {
        return Jwts.parserBuilder()
                .setSigningKey(key)
                .build()
                .parseClaimsJws(token)
                .getBody();
    }

    /**
     * 检查 Token 是否过期。
     * <p>M2 修复：仅 ExpiredJwtException 视为过期；签名/格式错误单独抛出，不混淆为"过期"。</p>
     */
    public boolean isExpired(String token) {
        try {
            Claims claims = parseToken(token);
            return claims.getExpiration().before(new Date());
        } catch (ExpiredJwtException e) {
            return true;
        } catch (JwtException e) {
            // 签名无效/格式错误等：不作为"过期"处理，抛出让调用方区分
            throw new IllegalArgumentException("Invalid JWT token", e);
        }
    }
}
