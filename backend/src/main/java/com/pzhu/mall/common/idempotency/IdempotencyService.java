package com.pzhu.mall.common.idempotency;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.config.RedisKeyPrefix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.Duration;

/**
 * #25 N-05：创建类接口请求幂等（基于 X-Request-Id + Redis SET NX）。
 * <p>同一用户同一作用域同一 requestId 在 10 分钟窗口内仅允许成功处理一次；
 * Redis 异常时降级放行，不阻塞正常业务。</p>
 */
@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /** 从当前 HTTP 请求读取 X-Request-Id（非 Web 线程/单测环境返回 null，跳过幂等） */
    public void check(String scope, Long userId) {
        String requestId = null;
        try {
            org.springframework.web.context.request.RequestAttributes attrs =
                    org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes) {
                requestId = ((org.springframework.web.context.request.ServletRequestAttributes) attrs)
                        .getRequest().getHeader("X-Request-Id");
            }
        } catch (Exception e) {
            log.debug("[幂等] 读取请求头失败，跳过 scope={}", scope);
        }
        check(scope, userId, requestId);
    }

    public void check(String scope, Long userId, String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return;
        }
        String rid = requestId.trim();
        if (rid.length() > 64) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "requestId 最长64字符");
        }
        if (stringRedisTemplate == null) {
            return;
        }
        try {
            String key = buildKey(scope, userId, rid);
            Boolean first = stringRedisTemplate.opsForValue()
                    .setIfAbsent(key, "1", Duration.ofMinutes(10));
            if (Boolean.FALSE.equals(first)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "请勿重复提交");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[幂等] Redis 写入失败，降级放行 scope={} userId={} requestId={}", scope, userId, rid, e);
        }
    }

    /** #25 N-05：业务执行失败时释放幂等键，允许同一 requestId 修正后重试（成功结果保留 10 分钟）。 */
    public void release(String scope, Long userId) {
        String requestId = currentRequestId();
        if (requestId == null || requestId.isBlank() || stringRedisTemplate == null) {
            return;
        }
        release(scope, userId, requestId.trim());
    }

    public void release(String scope, Long userId, String requestId) {
        if (requestId == null || requestId.isBlank() || stringRedisTemplate == null) {
            return;
        }
        try {
            stringRedisTemplate.delete(buildKey(scope, userId, requestId.trim()));
        } catch (Exception e) {
            log.warn("[幂等] 释放幂等键失败 scope={} userId={} requestId={}", scope, userId, requestId, e);
        }
    }

    private String currentRequestId() {
        try {
            org.springframework.web.context.request.RequestAttributes attrs =
                    org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes) {
                return ((org.springframework.web.context.request.ServletRequestAttributes) attrs)
                        .getRequest().getHeader("X-Request-Id");
            }
        } catch (Exception e) {
            log.debug("[幂等] 读取请求头失败");
        }
        return null;
    }

    private String buildKey(String scope, Long userId, String rid) {
        return "mall:idempotent:create:" + scope + ":" + (userId == null ? "anon" : userId) + ":" + rid;
    }
}