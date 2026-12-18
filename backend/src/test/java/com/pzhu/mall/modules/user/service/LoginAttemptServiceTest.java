package com.pzhu.mall.modules.user.service;

import com.pzhu.mall.common.config.RedisKeyPrefix;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 审计修复（P1-2）：登录失败限流 Key 命名空间隔离单元测试。
 *
 * <p>原实现 {@code LOGIN_FAIL + ":" + username + ":" + ip} 与 IP 维度（{@code :ip:}）、
 * 注册维度（{@code :register:}）共享同一层命名空间——当用户名为 "ip" / "register" 时会与
 * 限流键碰撞（可被用于绕过或误触发限流）。现统一增加 {@code :user:} 段。</p>
 */
class LoginAttemptServiceTest {

    private StringRedisTemplate stringRedisTemplate;
    private LoginAttemptService service;

    @BeforeEach
    void setUp() {
        stringRedisTemplate = mock(StringRedisTemplate.class);
        service = new LoginAttemptService();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(service, "trustedProxies", "");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<List> captureKeysOfExecuteCalls(int times) {
        ArgumentCaptor<List> captor = ArgumentCaptor.forClass(List.class);
        verify(stringRedisTemplate, times(times)).execute(any(RedisScript.class), captor.capture(), any());
        return captor.getAllValues();
    }

    @Test
    void recordFailure_userKeyIsolatedWithUserSegment() {
        // 无 Web 上下文时 getClientIp() 返回 "unknown"
        service.recordFailure("alice");

        List<List> keys = captureKeysOfExecuteCalls(2);
        assertEquals(RedisKeyPrefix.LOGIN_FAIL + ":user:alice:unknown", keys.get(0).get(0));
        assertEquals(RedisKeyPrefix.LOGIN_FAIL + ":ip:unknown", keys.get(1).get(0));
    }

    @Test
    void recordFailure_usernameIp_doesNotCollideWithIpKey() {
        // 用户名恰为 "ip"：旧实现会生成 "mall:login:fail:ip:unknown"，与 IP 维度键完全相同，
        // 单用户失败 5 次即触发 IP 级 30 次阈值，反之亦然（可被用于绕过限流）
        service.recordFailure("ip");

        List<List> keys = captureKeysOfExecuteCalls(2);
        Object userKey = keys.get(0).get(0);
        Object ipKey = keys.get(1).get(0);
        assertEquals(RedisKeyPrefix.LOGIN_FAIL + ":user:ip:unknown", userKey);
        assertEquals(RedisKeyPrefix.LOGIN_FAIL + ":ip:unknown", ipKey);
        assertNotEquals(userKey, ipKey, "用户名维度与 IP 维度键必须隔离");
    }

    @Test
    void recordFailure_usernameRegister_doesNotCollideWithRegisterKey() {
        service.recordFailure("register");

        List<List> keys = captureKeysOfExecuteCalls(2);
        assertEquals(RedisKeyPrefix.LOGIN_FAIL + ":user:register:unknown", keys.get(0).get(0));
        assertNotEquals(RedisKeyPrefix.LOGIN_FAIL + ":register:unknown", keys.get(0).get(0));
    }

    @Test
    void clear_deletesIsolatedUserKey() {
        service.clear("ip");

        verify(stringRedisTemplate).delete(RedisKeyPrefix.LOGIN_FAIL + ":user:ip:unknown");
    }
}
