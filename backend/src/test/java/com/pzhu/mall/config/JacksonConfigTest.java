package com.pzhu.mall.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 第6批 P0-2 验证：LocalDateTime 双格式（ISO 'T' 与空格分隔）反序列化兼容。
 */
class JacksonConfigTest {

    public static class Holder {
        public LocalDateTime time;
    }

    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        Jackson2ObjectMapperBuilderCustomizer customizer = new JacksonConfig().localDateTimeFlexibleDeserializer();
        Jackson2ObjectMapperBuilder builder = Jackson2ObjectMapperBuilder.json();
        customizer.customize(builder);
        mapper = builder.build();
    }

    @Test
    void deserialize_isoFormat_parses() throws Exception {
        Holder h = mapper.readValue("{\"time\":\"2026-01-01T10:20:30\"}", Holder.class);

        assertEquals(LocalDateTime.of(2026, 1, 1, 10, 20, 30), h.time);
    }

    @Test
    void deserialize_spaceFormat_parses() throws Exception {
        Holder h = mapper.readValue("{\"time\":\"2026-01-01 10:20:30\"}", Holder.class);

        assertEquals(LocalDateTime.of(2026, 1, 1, 10, 20, 30), h.time);
    }

    @Test
    void deserialize_blankOrNull_returnsNull() throws Exception {
        assertNull(mapper.readValue("{\"time\":\"\"}", Holder.class).time);
        assertNull(mapper.readValue("{\"time\":null}", Holder.class).time);
    }

    @Test
    void deserialize_invalidFormat_throws() {
        assertThrows(Exception.class,
                () -> mapper.readValue("{\"time\":\"2026/01/01 10:00\"}", Holder.class));
    }

    @Test
    void deserialize_bareLocalDateTime_parses() throws Exception {
        LocalDateTime t = mapper.readValue("\"2026-12-21 08:00:00\"", LocalDateTime.class);

        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 0, 0), t);
    }
}
