package com.pzhu.mall.modules.user.service;

import com.pzhu.mall.common.config.RedisKeyPrefix;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import javax.servlet.http.HttpServletRequest;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * LoginAttemptService 单元测试。
 *
 * <p>H-1 修复验证：客户端 IP 解析的可信代理逻辑——仅当请求直连来源 remoteAddr 属于配置的
 * 可信反向代理时，才读取 X-Forwarded-For / X-Real-IP；否则一律使用 remoteAddr，
 * 防止攻击者伪造代理头绕过"用户名 + IP"登录限流或伪造受害者 IP 制造锁定 DoS。</p>
 *
 * <p>审计修复（P1-2）：登录失败限流 Key 命名空间隔离——原实现
 * {@code LOGIN_FAIL + ":" + username + ":" + ip} 与 IP 维度（{@code :ip:}）、
 * 注册维度（{@code :register:}）共享同一层命名空间，用户名为 "ip"/"register" 时会与限流键碰撞。</p>
 */
class LoginAttemptServiceTest {

    private LoginAttemptService service;
    private StringRedisTemplate stringRedisTemplate;

    @BeforeEach
    void setUp() {
        stringRedisTemplate = mock(StringRedisTemplate.class);
        service = new LoginAttemptService();
        setField("stringRedisTemplate", stringRedisTemplate);
        setField("trustedProxies", "");
    }

    private void setTrustedProxies(String value) {
        setField("trustedProxies", value);
    }

    private void setField(String fieldName, Object value) {
        try {
            var field = LoginAttemptService.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(service, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static HttpServletRequest request(String remoteAddr, String xff, String xRealIp) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn(remoteAddr);
        when(req.getHeader("X-Forwarded-For")).thenReturn(xff);
        when(req.getHeader("X-Real-IP")).thenReturn(xRealIp);
        return req;
    }

    // ==================== H-1 可信代理 IP 解析 ====================

    @Test
    void resolveClientIp_noTrustedProxyConfig_ignoresForwardedHeaders() {
        // 默认（空配置）不信任任何代理：即便携带 XFF 也只认 remoteAddr
        setTrustedProxies("");
        HttpServletRequest req = request("1.2.3.4", "9.9.9.9", "8.8.8.8");
        assertEquals("1.2.3.4", service.resolveClientIp(req));
    }

    @Test
    void resolveClientIp_untrustedSource_ignoresForwardedHeaders() {
        // 配置了可信代理但直连来源不在列表内：代理头不可信
        setTrustedProxies("127.0.0.1");
        HttpServletRequest req = request("5.6.7.8", "9.9.9.9", "8.8.8.8");
        assertEquals("5.6.7.8", service.resolveClientIp(req));
    }

    @Test
    void resolveClientIp_trustedProxy_readsXForwardedForRightmostUntrusted() {
        // 安全修复：直连来源是可信代理时，从右往左取第一个非可信代理地址（右起地址由可信代理写入，不可被客户端伪造）
        setTrustedProxies("127.0.0.1");
        HttpServletRequest req = request("127.0.0.1", "9.9.9.9, 8.8.8.8", null);
        assertEquals("8.8.8.8", service.resolveClientIp(req));
    }

    @Test
    void resolveClientIp_trustedProxy_ignoresSpoofedLeftEntry() {
        // 客户端伪造 XFF 最左条目 1.2.3.4，经可信代理后追加真实地址 8.8.8.8：应识别为 8.8.8.8
        setTrustedProxies("127.0.0.1");
        HttpServletRequest req = request("127.0.0.1", "1.2.3.4, 8.8.8.8, 127.0.0.1", null);
        assertEquals("8.8.8.8", service.resolveClientIp(req));
    }

    @Test
    void resolveClientIp_trustedProxy_fallsBackToXRealIp() {
        // 无 XFF 时回退 X-Real-IP
        setTrustedProxies("127.0.0.1");
        HttpServletRequest req = request("127.0.0.1", null, "7.7.7.7");
        assertEquals("7.7.7.7", service.resolveClientIp(req));
    }

    @Test
    void resolveClientIp_trustedProxy_noHeaders_usesRemoteAddr() {
        // 可信代理但无任何代理头：回退 remoteAddr
        setTrustedProxies("127.0.0.1");
        HttpServletRequest req = request("127.0.0.1", null, null);
        assertEquals("127.0.0.1", service.resolveClientIp(req));
    }

    @Test
    void resolveClientIp_cidrMatch_trustsProxy() {
        // CIDR 命中：10.0.0.0/8 信任 10.1.2.3
        setTrustedProxies("10.0.0.0/8");
        HttpServletRequest req = request("10.1.2.3", "9.9.9.9", null);
        assertEquals("9.9.9.9", service.resolveClientIp(req));
    }

    @Test
    void resolveClientIp_cidrNoMatch_usesRemoteAddr() {
        // CIDR 未命中：11.x 不在 10.0.0.0/8 内
        setTrustedProxies("10.0.0.0/8");
        HttpServletRequest req = request("11.1.2.3", "9.9.9.9", null);
        assertEquals("11.1.2.3", service.resolveClientIp(req));
    }

    @Test
    void resolveClientIp_multipleEntries_matchesAny() {
        // 多条目任一命中即可信
        setTrustedProxies("127.0.0.1, 10.0.0.0/8");
        HttpServletRequest req = request("10.9.9.9", "6.6.6.6", null);
        assertEquals("6.6.6.6", service.resolveClientIp(req));
    }

    // ==================== 审计修复 P1-2：限流 Key 隔离 ====================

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

    // ==================== F-09：改密限速（userId + IP） ====================

    @Test
    void recordChangePasswordFailure_usesPwdKeyWithUserIdAndIp() {
        service.recordChangePasswordFailure(42L);

        List<List> keys = captureKeysOfExecuteCalls(1);
        assertEquals(RedisKeyPrefix.LOGIN_FAIL + ":pwd:42:unknown", keys.get(0).get(0));
    }

    @Test
    void checkChangePasswordAllowed_atThreshold_throws() {
        // 失败计数达到 5 次阈值 → 锁定拒绝
        var valueOps = mock(org.springframework.data.redis.core.ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(RedisKeyPrefix.LOGIN_FAIL + ":pwd:42:unknown")).thenReturn("5");

        assertThrows(com.pzhu.mall.common.exception.BusinessException.class,
                () -> service.checkChangePasswordAllowed(42L));
    }

    @Test
    void checkChangePasswordAllowed_belowThreshold_passes() {
        var valueOps = mock(org.springframework.data.redis.core.ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(RedisKeyPrefix.LOGIN_FAIL + ":pwd:42:unknown")).thenReturn("4");

        assertDoesNotThrow(() -> service.checkChangePasswordAllowed(42L));
    }

    @Test
    void clearChangePassword_deletesPwdKey() {
        service.clearChangePassword(42L);

        verify(stringRedisTemplate).delete(RedisKeyPrefix.LOGIN_FAIL + ":pwd:42:unknown");
    }
}
