package com.pzhu.mall.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StartupValidator 生产环境启动校验单元测试。
 * <p>安全修复验证：旧实现只拦截 "change-in-production"，无法识别 docker-compose 默认值
 * "change-me-in-production" 以及弱口令 root123，导致生产可以公开已知密钥启动。</p>
 */
class StartupValidatorTest {

    private static final String STRONG_JWT = "a9f3c1e7b24d8065f1a2c3d4e5f60718293a4b5c6d7e8f90";
    private static final String STRONG_DB = "S7rong!Db#Passw0rd_2026";

    private MockEnvironment prodEnv(String jwtSecret, String dbPassword) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        if (jwtSecret != null) {
            env.setProperty("jwt.secret", jwtSecret);
        }
        if (dbPassword != null) {
            env.setProperty("spring.datasource.password", dbPassword);
        }
        return env;
    }

    @Test
    void prod_composeDefaultJwtSecret_throws() {
        // docker-compose 旧默认值：必须被拦截
        StartupValidator validator = new StartupValidator(prodEnv("change-me-in-production", STRONG_DB));
        IllegalStateException ex = assertThrows(IllegalStateException.class, validator::validate);
        assertTrue(ex.getMessage().contains("JWT_SECRET"));
    }

    @Test
    void prod_legacyPlaceholderJwtSecret_throws() {
        StartupValidator validator = new StartupValidator(prodEnv("change-in-production", STRONG_DB));
        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void prod_devDefaultJwtSecret_throws() {
        StartupValidator validator = new StartupValidator(
                prodEnv("pzhu-mall-dev-secret-key-please-change-in-production", STRONG_DB));
        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void prod_shortJwtSecret_throws() {
        StartupValidator validator = new StartupValidator(prodEnv("short-secret-123456", STRONG_DB));
        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void prod_missingJwtSecret_throws() {
        StartupValidator validator = new StartupValidator(prodEnv(null, STRONG_DB));
        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void prod_defaultDbPasswordRoot123_throws() {
        StartupValidator validator = new StartupValidator(prodEnv(STRONG_JWT, "root123"));
        IllegalStateException ex = assertThrows(IllegalStateException.class, validator::validate);
        assertTrue(ex.getMessage().contains("DB_PASSWORD"));
    }

    @Test
    void prod_defaultDbPasswordRoot_throws() {
        StartupValidator validator = new StartupValidator(prodEnv(STRONG_JWT, "root"));
        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void prod_placeholderDbPassword_throws() {
        StartupValidator validator = new StartupValidator(prodEnv(STRONG_JWT, "replace-with-your-password"));
        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void prod_strongSecretAndPassword_passes() {
        StartupValidator validator = new StartupValidator(prodEnv(STRONG_JWT, STRONG_DB));
        assertDoesNotThrow(validator::validate);
    }

    @Test
    void timeoutConfig_nonPositive_throws() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev");
        env.setProperty("mall.order.timeout-minutes", "0");
        StartupValidator validator = new StartupValidator(env);
        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void timeoutConfig_notNumber_throws() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev");
        env.setProperty("mall.order.timeout-minutes", "abc");
        StartupValidator validator = new StartupValidator(env);
        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void dev_defaultSecrets_skipsValidation() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev");
        env.setProperty("jwt.secret", "change-me-in-production");
        env.setProperty("spring.datasource.password", "root123");
        StartupValidator validator = new StartupValidator(env);
        assertDoesNotThrow(validator::validate);
    }
}