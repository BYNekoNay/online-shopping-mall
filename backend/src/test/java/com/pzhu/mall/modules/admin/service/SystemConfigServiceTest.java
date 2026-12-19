package com.pzhu.mall.modules.admin.service;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.admin.entity.SystemConfig;
import com.pzhu.mall.modules.admin.mapper.SystemConfigMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 第10批 P0：系统配置单 key 脱敏与占位符防覆盖回归测试。 */
class SystemConfigServiceTest {

    private SystemConfigMapper systemConfigMapper;
    private SystemConfigService service;

    @BeforeEach
    void setUp() {
        systemConfigMapper = mock(SystemConfigMapper.class);
        service = new SystemConfigService();
        inject(service, "systemConfigMapper", systemConfigMapper);
    }

    @Test
    void getMasked_sensitiveNonEmpty_returnsMask() {
        when(systemConfigMapper.selectValueByKey("payment.secret")).thenReturn("real-secret");
        String masked = service.getMasked("payment.secret");
        assertEquals(SystemConfigService.MASK_VALUE, masked);
        // 内部读取仍拿到明文
        assertEquals("real-secret", service.get("payment.secret"));
    }

    @Test
    void getMasked_nonSensitive_returnsPlain() {
        when(systemConfigMapper.selectValueByKey("site.name")).thenReturn("商城");
        assertEquals("商城", service.getMasked("site.name"));
    }

    @Test
    void getMasked_sensitiveEmpty_returnsEmptyWithoutMask() {
        when(systemConfigMapper.selectValueByKey("payment.secret")).thenReturn("");
        assertEquals("", service.getMasked("payment.secret"));
    }

    @Test
    void upsert_sensitiveMaskPlaceholder_preservesOriginalValueOnlyUpdatesDescription() {
        SystemConfig exist = new SystemConfig();
        exist.setConfigKey("jwt.secret");
        exist.setConfigValue("original-secret-value");
        exist.setDescription("旧描述");
        when(systemConfigMapper.selectOne(any())).thenReturn(exist);

        service.upsert("jwt.secret", SystemConfigService.MASK_VALUE, "新描述");

        assertEquals("original-secret-value", exist.getConfigValue());
        assertEquals("新描述", exist.getDescription());
        verify(systemConfigMapper).updateById(exist);
        verify(systemConfigMapper, never()).insert(any());
    }

    @Test
    void upsert_sensitiveNewKeyWithMaskPlaceholder_throws() {
        when(systemConfigMapper.selectOne(any())).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.upsert("oauth.token", SystemConfigService.MASK_VALUE, "描述"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(systemConfigMapper, never()).insert(any());
    }

    @Test
    void upsert_sensitiveRealValue_updatesValue() {
        SystemConfig exist = new SystemConfig();
        exist.setConfigKey("jwt.secret");
        exist.setConfigValue("old");
        when(systemConfigMapper.selectOne(any())).thenReturn(exist);

        service.upsert("jwt.secret", "new-secret", "desc");

        assertEquals("new-secret", exist.getConfigValue());
        verify(systemConfigMapper).updateById(exist);
    }

    private static void inject(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}