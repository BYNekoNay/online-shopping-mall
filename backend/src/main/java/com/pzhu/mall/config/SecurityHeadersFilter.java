package com.pzhu.mall.config;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import javax.servlet.*;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 安全响应头过滤器。
 * <p>为所有响应添加基础安全头，防止常见 Web 攻击。</p>
 */
@Configuration
public class SecurityHeadersFilter {

    @Bean(name = "securityHeadersFilterBean")
    public FilterRegistrationBean<SecurityHeadersFilter.HeaderFilter> securityHeadersFilter() {
        FilterRegistrationBean<SecurityHeadersFilter.HeaderFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new HeaderFilter());
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    public static class HeaderFilter implements Filter {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response,
                             FilterChain chain) throws IOException, ServletException {
            HttpServletResponse httpResp = (HttpServletResponse) response;
            httpResp.setHeader("X-Content-Type-Options", "nosniff");
            httpResp.setHeader("X-Frame-Options", "SAMEORIGIN");
            httpResp.setHeader("X-XSS-Protection", "1; mode=block");
            // M11 修复：追加缺失的安全响应头
            // 第8批 P2：仅在 HTTPS 请求下下发 HSTS，纯 HTTP 环境不下发
            boolean httpsRequest = request.isSecure()
                    || "https".equalsIgnoreCase(((HttpServletRequest) request).getHeader("X-Forwarded-Proto"));
            if (httpsRequest) {
                httpResp.setHeader("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
            }
            httpResp.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
            httpResp.setHeader("Permissions-Policy", "geolocation=(), microphone=(), camera=()");
            // 安全修复：script-src 去除 'unsafe-inline'，降低 XSS 注入脚本执行面（Vue 构建产物为外部脚本，无需内联脚本）
            // 审计修复（P2）：img-src 放开 https:（商品图/头像可能来自外部图床或 OSS 域名）
            httpResp.setHeader("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: https:; font-src 'self' data:;");
            chain.doFilter(request, response);
        }
    }
}
