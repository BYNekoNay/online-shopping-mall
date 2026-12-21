package com.pzhu.mall.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Date;
import java.util.concurrent.TimeUnit;

/**
 * 第10批 P1：JWT 黑名单服务（登出 / 修改密码后吊销旧令牌）。
 *
 * <p>按令牌 SHA-256 摘要作为 Redis key，TTL 取 JWT 剩余有效期，令牌自然过期后自动清理。
 * Redis 异常时降级放行（不阻断登出/改密主流程，也不误伤正常请求）。</p>
 */
@Service
public class TokenBlacklistService {

    private static final Logger log = LoggerFactory.getLogger(TokenBlacklistService.class);

    private static final String KEY_PREFIX = "mall:auth:blacklist:";
    /** 第11批 P1：用户改密时间戳，用于拒绝改密前签发的所有旧 JWT（多端/泄露令牌） */
    private static final String PWD_CHANGED_PREFIX = "mall:auth:pwd_changed:";

    /** 与 JWT 有效期对齐；单测可覆盖，默认 7 天 */
    @Value("${jwt.expire-seconds:604800}")
    private long pwdChangedTtlSeconds = 604800L;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private JwtUtil jwtUtil;

    /** 吊销令牌：TTL = 令牌剩余有效期（秒）；已过期/非法令牌忽略。 */
    public void revoke(String token) {
        if (token == null || token.isBlank() || stringRedisTemplate == null || jwtUtil == null) {
            return;
        }
        try {
            Date expiration = jwtUtil.parseToken(token).getExpiration();
            long remainMs = expiration != null ? expiration.getTime() - System.currentTimeMillis() : 0L;
            if (remainMs <= 0) {
                return;
            }
            long ttlSeconds = Math.max(1L, (remainMs + 999L) / 1000L);
            stringRedisTemplate.opsForValue().set(keyOf(token), "1", ttlSeconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("[鉴权] 吊销 JWT 失败（忽略，令牌到期自动失效）", e);
        }
    }

    /** 记录用户改密时间（按秒截断，对齐 JWT iat 的 RFC 7519 整秒精度），拒绝早于该时间的旧令牌。 */
    public void markPasswordChanged(Long userId) {
        if (userId == null || stringRedisTemplate == null) {
            return;
        }
        try {
            // JWT iat 序列化为整秒，若存原始毫秒会导致改密同秒内重新登录的新令牌被误判为旧令牌
            long nowSecMs = (System.currentTimeMillis() / 1000L) * 1000L;
            stringRedisTemplate.opsForValue().set(
                    PWD_CHANGED_PREFIX + userId,
                    String.valueOf(nowSecMs),
                    Math.max(1L, pwdChangedTtlSeconds), TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("[鉴权] 记录改密时间失败 userId={}（当前令牌仍会被单张吊销）", userId, e);
        }
    }

    /** 判断令牌签发时间是否早于该用户最近一次改密时间；Redis 异常时返回 false（降级放行）。 */
    public boolean isIssuedBeforePasswordChange(Long userId, Date issuedAt) {
        if (userId == null || stringRedisTemplate == null) {
            return false;
        }
        try {
            String changedAt = stringRedisTemplate.opsForValue().get(PWD_CHANGED_PREFIX + userId);
            if (changedAt == null || changedAt.isBlank()) {
                return false;
            }
            // 统一按秒比较（issuedAt 毫秒位恒为 .000，历史存量毫秒值也兼容）
            long changedAtSec = Long.parseLong(changedAt.trim()) / 1000L;
            long issuedAtSec = issuedAt != null ? issuedAt.getTime() / 1000L : 0L;
            return issuedAtSec < changedAtSec;
        } catch (Exception e) {
            log.warn("[鉴权] 查询改密时间失败 userId={}（降级放行）", userId, e);
            return false;
        }
    }

    /** 判断令牌是否已被吊销；Redis 异常时返回 false（降级放行）。 */
    public boolean isRevoked(String token) {
        if (token == null || token.isBlank() || stringRedisTemplate == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(stringRedisTemplate.hasKey(keyOf(token)));
        } catch (Exception e) {
            log.warn("[鉴权] 查询 JWT 黑名单失败（降级放行）", e);
            return false;
        }
    }

    private String keyOf(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(KEY_PREFIX.length() + hash.length * 2);
            sb.append(KEY_PREFIX);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 为 JCA 必备算法，实际不会缺失；兜底用 hashCode 保证黑名单键仍可生成
            return KEY_PREFIX + Integer.toHexString(token.hashCode());
        }
    }
}