package com.pzhu.mall.config;

import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 生产环境启动校验。
 * <p>确保关键敏感配置在生产模式下已正确设置，避免使用不安全的默认值启动。</p>
 */
@Component
public class StartupValidator {

    private final Environment env;

    public StartupValidator(Environment env) {
        this.env = env;
    }

    @EventListener(ApplicationStartedEvent.class)
    public void validate() {
        String[] activeProfiles = env.getActiveProfiles();
        boolean isProd = false;
        for (String profile : activeProfiles) {
            if ("prod".equalsIgnoreCase(profile)) {
                isProd = true;
                break;
            }
        }
        // 订单超时配置需始终合法：非法值会导致 OrderTimeoutTask 永不取消或启动失败
        String timeoutRaw = env.getProperty("mall.order.timeout-minutes", "30");
        int timeoutMinutes;
        try {
            timeoutMinutes = Integer.parseInt(timeoutRaw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("mall.order.timeout-minutes 必须为正整数，当前值: " + timeoutRaw);
        }
        if (timeoutMinutes <= 0) {
            throw new IllegalStateException("mall.order.timeout-minutes 必须大于 0，当前值: " + timeoutRaw);
        }

        if (!isProd) return;

        // 校验 JWT_SECRET 非默认值：必须是足够长度的随机密钥，且不含任何占位符特征
        // 注意：旧实现只匹配 "change-in-production"，与 docker-compose 默认值 "change-me-in-production" 不一致导致校验被绕过
        String jwtSecret = env.getProperty("jwt.secret", "");
        if (jwtSecret.isBlank()
                || jwtSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32
                || isPlaceholder(jwtSecret)) {
            throw new IllegalStateException(
                    "生产环境必须设置 JWT_SECRET 环境变量，禁止使用默认/占位/弱密钥（至少 32 字节）");
        }

        // 校验数据库密码非默认值
        String dbPassword = env.getProperty("spring.datasource.password", "");
        if (dbPassword.isBlank()
                || dbPassword.equalsIgnoreCase("root")
                || dbPassword.equalsIgnoreCase("root123")
                || isPlaceholder(dbPassword)) {
            throw new IllegalStateException(
                    "生产环境必须设置 DB_PASSWORD 环境变量，禁止使用默认/弱密码");
        }
    }

    /**
     * 识别常见的占位符/默认密钥特征（大小写不敏感）。
     */
    private boolean isPlaceholder(String value) {
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("change-me")
                || lower.contains("change-in-production")
                || lower.contains("changeme")
                || lower.contains("replace-with")
                || lower.contains("placeholder")
                || lower.contains("pzhu-mall-dev")
                || lower.contains("your-secret")
                || lower.contains("your-secret-key");
    }
}
