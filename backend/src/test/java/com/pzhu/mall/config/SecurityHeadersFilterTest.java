package com.pzhu.mall.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 安全响应头验证：基础安全头恒下发、HSTS 仅 HTTPS 下发、CSP 不含 script unsafe-inline。
 */
class SecurityHeadersFilterTest {

    private SecurityHeadersFilter.HeaderFilter filter;

    @BeforeEach
    void setUp() {
        filter = new SecurityHeadersFilter.HeaderFilter();
    }

    @Test
    void httpRequest_setsBaseHeadersWithoutHsts() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        assertEquals("SAMEORIGIN", response.getHeader("X-Frame-Options"));
        assertEquals("1; mode=block", response.getHeader("X-XSS-Protection"));
        assertEquals("strict-origin-when-cross-origin", response.getHeader("Referrer-Policy"));
        assertEquals("geolocation=(), microphone=(), camera=()", response.getHeader("Permissions-Policy"));
        assertNull(response.getHeader("Strict-Transport-Security"));
    }

    @Test
    void httpsRequest_setsHsts() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSecure(true);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals("max-age=31536000; includeSubDomains",
                response.getHeader("Strict-Transport-Security"));
    }

    @Test
    void forwardedProtoHttps_setsHsts() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Forwarded-Proto", "https");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals("max-age=31536000; includeSubDomains",
                response.getHeader("Strict-Transport-Security"));
    }

    @Test
    void csp_blocksInlineScriptButAllowsHttpsImages() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(new MockHttpServletRequest(), response, new MockFilterChain());

        String csp = response.getHeader("Content-Security-Policy");
        assertNotNull(csp);
        assertTrue(csp.contains("script-src 'self';"), csp);
        assertFalse(csp.contains("script-src 'self' 'unsafe-inline'"), csp);
        assertTrue(csp.contains("img-src 'self' data: https:;"), csp);
    }

    @Test
    void registration_coversAllPathsWithHighestPrecedence() {
        var registration = new SecurityHeadersFilter().securityHeadersFilter();

        assertTrue(registration.getUrlPatterns().contains("/*"));
        assertEquals(org.springframework.core.Ordered.HIGHEST_PRECEDENCE, registration.getOrder());
    }
}
