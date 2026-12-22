package com.pzhu.mall.security;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JwtInterceptorTest {

    @AfterEach
    void tearDown() {
        LoginUserContext.clear();
    }

    private final JwtUtil jwtUtil;
    private final AccountStatusService accountStatusService;

    JwtInterceptorTest() throws Exception {
        this.jwtUtil = new JwtUtil();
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
        // H-2 修复适配：默认放行所有账号并返回消费者角色，单个测试可覆盖 getActiveRole 行为
        this.accountStatusService = mock(AccountStatusService.class);
        when(accountStatusService.getActiveRole(anyLong())).thenReturn(1);
    }

    private JwtInterceptor createInterceptor() {
        return new JwtInterceptor(jwtUtil, accountStatusService);
    }

    @Test
    void whitelist_withoutToken_returnsTrue() throws Exception {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        when(request.getRequestURI()).thenReturn("/api/products");
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeader("Authorization")).thenReturn(null);

        assertTrue(interceptor.preHandle(request, response, null));
    }

    @Test
    void whitelist_withToken_setsUserContext() throws Exception {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        String token = jwtUtil.generateToken(100L, 1);
        when(request.getRequestURI()).thenReturn("/api/products");
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);

        assertTrue(interceptor.preHandle(request, response, null));
        assertEquals(100L, LoginUserContext.getCurrentUserId());
        assertEquals(1, LoginUserContext.getCurrentRole());
    }

    @Test
    void whitelist_withExpiredToken_returnsTrueAndDoesNotSetContext() throws Exception {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        String expiredToken;
        {
            var key = io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                    "test-secret-key-for-unit-test-only-1234567890".getBytes());
            long now = System.currentTimeMillis();
            expiredToken = io.jsonwebtoken.Jwts.builder()
                    .setSubject("100")
                    .claim("role", 1)
                    .setIssuedAt(new java.util.Date(now - 7_200_000L))
                    .setExpiration(new java.util.Date(now - 3_600_000L))
                    .signWith(key, io.jsonwebtoken.SignatureAlgorithm.HS256)
                    .compact();
        }

        when(request.getRequestURI()).thenReturn("/api/products");
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeader("Authorization")).thenReturn("Bearer " + expiredToken);

        assertTrue(interceptor.preHandle(request, response, null));
        assertNull(LoginUserContext.getCurrentUserId());
        assertNull(LoginUserContext.getCurrentRole());
    }

    @Test
    void whitelist_withInvalidToken_returnsTrueAndDoesNotSetContext() throws Exception {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        when(request.getRequestURI()).thenReturn("/api/products");
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeader("Authorization")).thenReturn("Bearer not-a-valid-token");

        assertTrue(interceptor.preHandle(request, response, null));
        assertNull(LoginUserContext.getCurrentUserId());
        assertNull(LoginUserContext.getCurrentRole());
    }

    @Test
    void protectedEndpoint_withoutToken_throwsUnauthorized() throws Exception {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        when(request.getRequestURI()).thenReturn("/api/user/profile");
        when(request.getHeader("Authorization")).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> interceptor.preHandle(request, response, null));
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getCode());
    }

    @Test
    void protectedEndpoint_withInvalidToken_throwsUnauthorized() throws Exception {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        when(request.getRequestURI()).thenReturn("/api/user/profile");
        when(request.getHeader("Authorization")).thenReturn("Bearer invalid");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> interceptor.preHandle(request, response, null));
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getCode());
    }

    @Test
    void protectedEndpoint_withValidToken_returnsTrue() throws Exception {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        String token = jwtUtil.generateToken(200L, 2);
        when(request.getRequestURI()).thenReturn("/api/user/profile");
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);

        assertTrue(interceptor.preHandle(request, response, null));
    }

    @Test
    void protectedEndpoint_disabledAccount_throwsAccountDisabled() throws Exception {
        // H-2 修复验证：token 有效但账号已禁用 → 立即失效，抛 ACCOUNT_DISABLED
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        String token = jwtUtil.generateToken(300L, 1);
        when(request.getRequestURI()).thenReturn("/api/user/profile");
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(accountStatusService.getActiveRole(300L)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> interceptor.preHandle(request, response, null));
        assertEquals(ErrorCode.ACCOUNT_DISABLED.getCode(), ex.getCode());
        assertNull(LoginUserContext.getCurrentUserId());
    }

    @Test
    void whitelist_disabledAccount_anonymousNoContext() throws Exception {
        // H-2 修复验证：白名单路径账号被禁用 → 放行但按匿名（不写入上下文）
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        String token = jwtUtil.generateToken(300L, 1);
        when(request.getRequestURI()).thenReturn("/api/products");
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(accountStatusService.getActiveRole(300L)).thenReturn(null);

        assertTrue(interceptor.preHandle(request, response, null));
        assertNull(LoginUserContext.getCurrentUserId());
    }

    @Test
    void protectedEndpoint_activeAccount_setsContext() throws Exception {
        // H-2 修复验证：账号正常时受保护路径正常放行并写入上下文
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        String token = jwtUtil.generateToken(400L, 1);
        when(request.getRequestURI()).thenReturn("/api/user/profile");
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(accountStatusService.getActiveRole(400L)).thenReturn(1);

        assertTrue(interceptor.preHandle(request, response, null));
        assertEquals(400L, LoginUserContext.getCurrentUserId());
        assertEquals(1, LoginUserContext.getCurrentRole());
        LoginUserContext.clear();
    }

    @Test
    void protectedEndpoint_tokenRoleAdminButDbRoleConsumer_usesDbRole() throws Exception {
        // 安全修复验证：token 中 role=3，但数据库已将该用户降级为 1 → 上下文必须以数据库角色为准
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        String token = jwtUtil.generateToken(500L, 3);
        when(request.getRequestURI()).thenReturn("/api/admin/users");
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(accountStatusService.getActiveRole(500L)).thenReturn(1);

        assertTrue(interceptor.preHandle(request, response, null));
        assertEquals(500L, LoginUserContext.getCurrentUserId());
        assertEquals(1, LoginUserContext.getCurrentRole());
        LoginUserContext.clear();
    }

    @Test
    void whitelist_tokenRoleAdminButDbRoleMerchant_usesDbRole() throws Exception {
        // 白名单可选登录路径同样以数据库角色为准
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        String token = jwtUtil.generateToken(600L, 3);
        when(request.getRequestURI()).thenReturn("/api/products");
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(accountStatusService.getActiveRole(600L)).thenReturn(2);

        assertTrue(interceptor.preHandle(request, response, null));
        assertEquals(600L, LoginUserContext.getCurrentUserId());
        assertEquals(2, LoginUserContext.getCurrentRole());
        LoginUserContext.clear();
    }

    // ==================== 审计修复（P1-5）：商品白名单收紧 ====================

    private boolean preHandle(String uri, String method, String authHeader) {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(request.getRequestURI()).thenReturn(uri);
        when(request.getMethod()).thenReturn(method);
        when(request.getHeader("Authorization")).thenReturn(authHeader);
        return interceptor.preHandle(request, response, null);
    }

    @Test
    void publicProductGetEndpoints_anonymousAllowed() {
        // 公开只读端点（GET）仍匿名放行
        assertTrue(preHandle("/api/products", "GET", null));
        assertTrue(preHandle("/api/products/", "GET", null));
        assertTrue(preHandle("/api/products/search", "GET", null));
        assertTrue(preHandle("/api/products/categories/tree", "GET", null));
        assertTrue(preHandle("/api/products/123", "GET", null));
        assertTrue(preHandle("/api/products/123/reviews", "GET", null));
        assertTrue(preHandle("/api/products/123/rating", "GET", null));
    }

    @Test
    void privateProductEndpoints_anonymousRejected() {
        // 审计修复（P1-5）：原 "/api/products/" 前缀白名单把"我的"私有端点暴露给匿名用户
        for (String uri : new String[]{"/api/products/search/history", "/api/products/browse-history"}) {
            BusinessException ex = assertThrows(BusinessException.class,
                    () -> preHandle(uri, "GET", null));
            assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getCode(), uri);
        }
    }

    @Test
    void productNonGetMethods_anonymousRejected() {
        // 商品路径仅 GET 公开，写操作一律要求登录
        BusinessException ex = assertThrows(BusinessException.class,
                () -> preHandle("/api/products/123", "POST", null));
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getCode());
    }

    @Test
    void privateProductEndpoint_withToken_allowed() {
        String token = jwtUtil.generateToken(700L, 1);
        assertTrue(preHandle("/api/products/search/history", "GET", "Bearer " + token));
        assertEquals(700L, LoginUserContext.getCurrentUserId());
        LoginUserContext.clear();
    }

    @Test
    void afterCompletion_clearsUserContext() throws Exception {
        JwtInterceptor interceptor = createInterceptor();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        // Set context first
        LoginUserContext.set(1L, 1);
        assertNotNull(LoginUserContext.getCurrentUserId());

        // afterCompletion should clear it
        interceptor.afterCompletion(request, response, null, null);
        assertNull(LoginUserContext.getCurrentUserId());
        assertNull(LoginUserContext.getCurrentRole());
    }
}
