package com.pzhu.mall.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * 全局 Jackson 时间反序列化兼容配置。
 *
 * <p>审计修复（第6批 P0-2）：管理端优惠券/促销的 {@code LocalDateTime} 入参在历史上可能以
 * ISO-8601（{@code 2026-01-01T00:00:00}）或空格分隔（{@code 2026-01-01 00:00:00}）两种形式提交。
 * Spring Boot 默认只接受 ISO 'T' 格式，空格格式会直接 400。本配置统一兼容两种输入，
 * 输出序列化格式保持不变，避免影响既有接口契约。</p>
 */
@Configuration
public class JacksonConfig {

    private static final DateTimeFormatter SPACE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer localDateTimeFlexibleDeserializer() {
        return builder -> builder.deserializerByType(LocalDateTime.class, new LocalDateTimeFlexibleDeserializer());
    }

    /** 兼容 ISO 'T' 与空格分隔两种 LocalDateTime 输入的反序列化器（静态类，避免匿名内部类持有外层引用）。 */
    private static final class LocalDateTimeFlexibleDeserializer extends JsonDeserializer<LocalDateTime> {

        @Override
        public LocalDateTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            String text = p.getText();
            if (text == null || text.trim().isEmpty()) {
                return null;
            }
            String trimmed = text.trim();
            try {
                if (trimmed.indexOf('T') >= 0) {
                    return LocalDateTime.parse(trimmed, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
                }
                return LocalDateTime.parse(trimmed, SPACE_FORMAT);
            } catch (DateTimeParseException e) {
                return (LocalDateTime) ctxt.handleWeirdStringValue(LocalDateTime.class, trimmed,
                        "时间格式应为 yyyy-MM-dd'T'HH:mm:ss 或 yyyy-MM-dd HH:mm:ss");
            }
        }
    }
}