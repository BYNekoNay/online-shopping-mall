package com.pzhu.mall.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * #9：Refresh Token 服务（单次轮换、服务端仅存哈希可吊销）。
 *
 * <p>登录发放随机 refresh token（默认 7 天），Redis 仅保存 SHA-256 摘要与归属用户。
 * 刷新时原子消费旧 token 并签发新 token，旧 refresh 立即失效；改密时按用户
 * 索引集合吊销其全部 refresh token 链。Redis 不可用时刷新直接失败（fail-closed），
 * 仅影响刷新，已签发 access token 的最长可用窗口不超过 access 有效期（默认 30 分钟）。</p>
 */
@Service
public class RefreshTokenService {

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenService.class);

    private static final String TOKEN_PREFIX = "mall:auth:refresh:";
    private static final String USER_INDEX_PREFIX = "mall:auth:user-refresh:";
    private static final SecureRandom RANDOM = new SecureRandom();

    @Value("${jwt.refresh-expire-seconds:604800}")
    private long refreshExpireSeconds = 604800L;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /** 签发 refresh token，返回明文（仅此一次可见，Redis 只存哈希）。 */
    public String issue(Long userId) {
        if (userId == null || stringRedisTemplate == null) {
            return null;
        }
        try {
            byte[] bytes = new byte[32];
            RANDOM.nextBytes(bytes);
            String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            String hash = hash(raw);
            long ttl = Math.max(60L, refreshExpireSeconds);
            stringRedisTemplate.opsForValue().set(TOKEN_PREFIX + hash, String.valueOf(userId), ttl, TimeUnit.SECONDS);
            String indexKey = USER_INDEX_PREFIX + userId;
            stringRedisTemplate.opsForSet().add(indexKey, hash);
            stringRedisTemplate.expire(indexKey, ttl, TimeUnit.SECONDS);
            return raw;
        } catch (Exception e) {
            log.warn("[鉴权] 签发 refresh token 失败 userId={}（本次仅返回 access token）", userId, e);
            return null;
        }
    }

    /**
     * 原子消费 refresh token：成功返回 userId，旧 token 立即失效；无效/已用/Redis 异常返回 null。
     */
    public Long consume(String rawToken) {
        if (rawToken == null || rawToken.isBlank() || stringRedisTemplate == null) {
            return null;
        }
        try {
            String hash = hash(rawToken);
            String key = TOKEN_PREFIX + hash;
            String userIdStr;
            try {
                userIdStr = stringRedisTemplate.opsForValue().getAndDelete(key);
            } catch (UnsupportedOperationException e) {
                // 兼容较低版本 Spring Data Redis：退化为 GET + DEL
                userIdStr = stringRedisTemplate.opsForValue().get(key);
                if (userIdStr != null) {
                    stringRedisTemplate.delete(key);
                }
            }
            if (userIdStr == null || userIdStr.isBlank()) {
                return null;
            }
            Long userId = Long.parseLong(userIdStr.trim());
            stringRedisTemplate.opsForSet().remove(USER_INDEX_PREFIX + userId, hash);
            return userId;
        } catch (Exception e) {
            log.warn("[鉴权] 消费 refresh token 失败（按无效处理）", e);
            return null;
        }
    }

    /** 登出时吊销指定 refresh token。 */
    public void revoke(String rawToken) {
        if (rawToken == null || rawToken.isBlank() || stringRedisTemplate == null) {
            return;
        }
        try {
            String hash = hash(rawToken);
            String key = TOKEN_PREFIX + hash;
            String userIdStr = stringRedisTemplate.opsForValue().get(key);
            stringRedisTemplate.delete(key);
            if (userIdStr != null && !userIdStr.isBlank()) {
                stringRedisTemplate.opsForSet().remove(USER_INDEX_PREFIX + userIdStr.trim(), hash);
            }
        } catch (Exception e) {
            log.warn("[鉴权] 吊销 refresh token 失败（到期自动失效）", e);
        }
    }

    /** 改密时吊销该用户所有 refresh token 链。 */
    public void revokeAllForUser(Long userId) {
        if (userId == null || stringRedisTemplate == null) {
            return;
        }
        try {
            String indexKey = USER_INDEX_PREFIX + userId;
            Set<String> hashes = stringRedisTemplate.opsForSet().members(indexKey);
            if (hashes != null) {
                for (String hash : hashes) {
                    if (hash != null && !hash.isBlank()) {
                        stringRedisTemplate.delete(TOKEN_PREFIX + hash);
                    }
                }
            }
            stringRedisTemplate.delete(indexKey);
        } catch (Exception e) {
            log.warn("[鉴权] 按用户吊销 refresh token 失败 userId={}", userId, e);
        }
    }

    /** 暴露给测试验证 Redis key 规则。 */
    static String hash(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}