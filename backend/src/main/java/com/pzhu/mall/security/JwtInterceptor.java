package com.pzhu.mall.security;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

@Component
public class JwtInterceptor implements HandlerInterceptor {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(JwtInterceptor.class);

    private final JwtUtil jwtUtil;
    private final AccountStatusService accountStatusService;

    /** 第10批 P1：JWT 黑名单（字段注入，保持既有构造函数签名兼容单测） */
    @javax.annotation.Resource
    private TokenBlacklistService tokenBlacklistService;

    private static final String[] WHITE_LIST = {
            "/api/auth/register",
            "/api/auth/login",
            "/api/auth/refresh",
            "/api/auth/logout",
            "/api/recommend/guess-you-like",
            "/api/recommend/similar/",
            "/api/promotions/active",
            "/api/behavior/page-view",
            // 第8批：leave 端点必须鉴权，不再前缀放行 /api/behavior/page-view/
            // FRONT-01 修复：推荐位曝光/点击埋点加入白名单（匿名放行），与 BehaviorController 匿名处理配套，
            // 防止匿名用户浏览首页时被 10002 强制跳转登录
            "/api/behavior/recommend-exposure",
            "/api/behavior/recommend-click"
    };

    /**
     * 审计修复（P1-5）：商品公开只读端点（仅 GET）。
     *
     * <p>原白名单含 {@code "/api/products"}（精确）与 {@code "/api/products/"}（前缀），
     * 前缀匹配会把 {@code /api/products/search/history}、{@code /api/products/browse-history}
     * 等"我的"私有端点一并匿名放行；这些端点内部读取
     * {@code LoginUserContext.getCurrentUserId()} 得到 null，导致 500 或语义错乱。</p>
     *
     * <p>现仅精确放行以下 GET 端点：
     * {@code /api/products}、{@code /api/products/}、{@code /api/products/search}、
     * {@code /api/products/categories/tree}、{@code /api/products/{id}}、
     * {@code /api/products/{id}/reviews}、{@code /api/products/{id}/rating}。</p>
     */
    private static final java.util.regex.Pattern PUBLIC_PRODUCT_GET = java.util.regex.Pattern.compile(
            "^/api/products(?:/search|/categories/tree|/\\d+(?:/(?:reviews|rating))?)?/?$");

    public JwtInterceptor(JwtUtil jwtUtil, AccountStatusService accountStatusService) {
        this.jwtUtil = jwtUtil;
        this.accountStatusService = accountStatusService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        boolean ok = false;
        try {
            boolean result = doPreHandle(request, response, handler);
            ok = true;
            return result;
        } finally {
            // 鉴权失败时清理 ThreadLocal 防泄漏（成功路径的上下文由 afterCompletion 清理）
            if (!ok) {
                LoginUserContext.clear();
            }
        }
    }

    private boolean doPreHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String uri = request.getRequestURI();

        if (isWhiteListed(uri, request.getMethod())) {
            String authHeader = request.getHeader("Authorization");
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                String token = authHeader.substring(7);
                try {
                    if (!jwtUtil.isExpired(token)
                            && (tokenBlacklistService == null || !tokenBlacklistService.isRevoked(token))) {
                        var claims = jwtUtil.parseToken(token);
                        Long userId = Long.parseLong(claims.getSubject());
                        // 第11批 P1：可选登录路径同样拒绝改密前签发的旧令牌
                        if (tokenBlacklistService != null
                                && tokenBlacklistService.isIssuedBeforePasswordChange(userId, claims.getIssuedAt())) {
                            return true;
                        }
                        // 安全修复：角色以数据库/缓存中的最新值为准，不再信任 token 中的 role 声明
                        // （管理员降级、商家撤权后旧 token 立即失效；店铺审核升级也可即时生效）
                        Integer activeRole = accountStatusService.getActiveRole(userId);
                        // H-2 修复：白名单路径为可选登录，账号已禁用/注销时按匿名处理（不写入上下文）
                        if (activeRole != null) {
                            LoginUserContext.set(userId, activeRole);
                        }
                    }
                } catch (io.jsonwebtoken.JwtException | IllegalArgumentException
                        | org.springframework.dao.DataAccessException e) {
                    // 可选登录解析失败（令牌非法/过期、subject 非数字、账号状态查询失败）按匿名继续，
                    // 白名单路径不阻断；仅记 debug 便于排查异常令牌
                    log.debug("[鉴权] 可选登录令牌解析失败，按匿名处理 path={}", request.getRequestURI(), e);
                }
            }
            return true;
        }

        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new com.pzhu.mall.common.exception.BusinessException(com.pzhu.mall.common.enums.ErrorCode.UNAUTHORIZED);
        }

        String token = authHeader.substring(7);
        // 第11批 P2：先验签/判过期，避免垃圾 Bearer 请求白打 Redis 黑名单
        try {
            if (jwtUtil.isExpired(token)) {
                throw new com.pzhu.mall.common.exception.BusinessException(com.pzhu.mall.common.enums.ErrorCode.UNAUTHORIZED);
            }
        } catch (IllegalArgumentException e) {
            // isExpired() 对签名/格式无效 Token 抛出 IllegalArgumentException，统一转为 UNAUTHORIZED
            throw new com.pzhu.mall.common.exception.BusinessException(com.pzhu.mall.common.enums.ErrorCode.UNAUTHORIZED);
        }
        // 第10批 P1：已登出/改密吊销的令牌立即失效
        if (tokenBlacklistService != null && tokenBlacklistService.isRevoked(token)) {
            throw new com.pzhu.mall.common.exception.BusinessException(com.pzhu.mall.common.enums.ErrorCode.UNAUTHORIZED);
        }

        try {
            var claims = jwtUtil.parseToken(token);
            Long userId = Long.parseLong(claims.getSubject());
            // 第11批 P1：改密后拒绝该用户改密前签发的所有旧令牌（覆盖其他设备/泄露令牌）
            if (tokenBlacklistService != null
                    && tokenBlacklistService.isIssuedBeforePasswordChange(userId, claims.getIssuedAt())) {
                throw new com.pzhu.mall.common.exception.BusinessException(
                        com.pzhu.mall.common.enums.ErrorCode.UNAUTHORIZED);
            }
            // 安全修复：角色取数据库/缓存中的最新值（覆盖 token 内的 role 声明），
            // 使管理员降级、商家撤权立即生效，避免旧 token 在最长 7 天内继续持有原角色
            Integer activeRole = accountStatusService.getActiveRole(userId);
            // H-2 修复：受保护路径校验账号状态，禁用账号的旧 token 立即失效（不再等到 7 天过期）
            if (activeRole == null) {
                throw new com.pzhu.mall.common.exception.BusinessException(com.pzhu.mall.common.enums.ErrorCode.ACCOUNT_DISABLED);
            }
            LoginUserContext.set(userId, activeRole);
        } catch (com.pzhu.mall.common.exception.BusinessException e) {
            throw e;
        } catch (io.jsonwebtoken.JwtException | IllegalArgumentException
                | org.springframework.dao.DataAccessException e) {
            // 令牌验签/解析失败、subject 非数字、账号状态查询失败统一按未授权处理
            throw new com.pzhu.mall.common.exception.BusinessException(com.pzhu.mall.common.enums.ErrorCode.UNAUTHORIZED);
        }

        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        LoginUserContext.clear();
    }

    private boolean isWhiteListed(String uri, String method) {
        for (String pattern : WHITE_LIST) {
            if (pattern.endsWith("/")) {
                // 前缀匹配时，确保后续路径不是 admin/ 等受保护路径（M1 修复：toLowerCase 防大小写绕过）
                if (uri.startsWith(pattern)) {
                    String remaining = uri.substring(pattern.length());
                    if (!remaining.isEmpty() && !remaining.toLowerCase().startsWith("admin")) {
                        return true;
                    }
                }
            } else if (uri.equals(pattern)) {
                return true;
            }
        }
        // 审计修复（P1-5）：商品公开只读端点仅对 GET 放行（见 PUBLIC_PRODUCT_GET 注释）
        return "GET".equalsIgnoreCase(method) && PUBLIC_PRODUCT_GET.matcher(uri).matches();
    }
}
