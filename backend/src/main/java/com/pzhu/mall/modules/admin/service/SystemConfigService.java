package com.pzhu.mall.modules.admin.service;

import com.pzhu.mall.modules.admin.entity.SystemConfig;
import com.pzhu.mall.modules.admin.mapper.SystemConfigMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 系统参数配置服务。
 */
@Service
public class SystemConfigService {

    private static final Logger log = LoggerFactory.getLogger(SystemConfigService.class);

    /** 第10批 P0：敏感配置脱敏占位符 */
    public static final String MASK_VALUE = "******";

    /** 第10批 P0：统一敏感 key 判定（secret/token/password）。 */
    public static boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("secret") || lower.contains("token") || lower.contains("password");
    }

    @Resource
    private SystemConfigMapper systemConfigMapper;

    @Resource
    private OperationLogService operationLogService;

    /**
     * 获取指定 key 的配置值。
     */
    public String get(String key) {
        return systemConfigMapper.selectValueByKey(key);
    }

    /** #22：读取正整数配置，缺失/非法时返回默认值。 */
    public int getPositiveInt(String key, int defaultValue) {
        try {
            String value = get(key);
            if (value == null || value.trim().isEmpty()) {
                return defaultValue;
            }
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (Exception e) {
            log.warn("[系统配置] 读取整数配置失败 key={}，使用默认值 {}", key, defaultValue);
            return defaultValue;
        }
    }

    /**
     * 第10批 P0：管理端单 key 查询，敏感配置非空时返回脱敏占位符。
     * 内部业务读取统一调用 {@link #get(String)} 获取明文。
     */
    public String getMasked(String key) {
        String value = get(key);
        if (isSensitiveKey(key) && value != null && !value.isEmpty()) {
            return MASK_VALUE;
        }
        return value;
    }

    /**
     * 获取全部配置（以 Map 形式）。
     */
    public java.util.Map<String, String> getAll() {
        List<SystemConfig> list = systemConfigMapper.selectList(null);
        java.util.Map<String, String> map = new java.util.HashMap<>();
        for (SystemConfig c : list) {
            if (c.getConfigKey() != null) {
                String k = c.getConfigKey();
                boolean sensitive = isSensitiveKey(k);
                map.put(k, sensitive && c.getConfigValue() != null && !c.getConfigValue().isEmpty()
                        ? MASK_VALUE : c.getConfigValue());
            }
        }
        return map;
    }

    /**
     * 更新或创建配置（upsert）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void upsert(String key, String value, String description) {
        SystemConfig exist = systemConfigMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SystemConfig>()
                        .eq(SystemConfig::getConfigKey, key)
                        .last("LIMIT 1")
        );
        boolean maskPlaceholder = isSensitiveKey(key) && MASK_VALUE.equals(value);
        if (exist != null) {
            // 第10批 P0：敏感配置提交脱敏占位符时保留原密钥，仅允许更新描述
            if (!maskPlaceholder) {
                exist.setConfigValue(value);
            }
            exist.setDescription(description);
            exist.setUpdateTime(LocalDateTime.now());
            systemConfigMapper.updateById(exist);
        } else {
            if (maskPlaceholder) {
                throw new com.pzhu.mall.common.exception.BusinessException(
                        com.pzhu.mall.common.enums.ErrorCode.PARAM_ERROR,
                        "敏感配置不能设置为脱敏占位符");
            }
            exist = new SystemConfig();
            exist.setConfigKey(key);
            exist.setConfigValue(value);
            exist.setDescription(description);
            exist.setUpdateTime(LocalDateTime.now());
            systemConfigMapper.insert(exist);
        }
        // 安全修复：日志不再打印配置明文值（可能包含密钥/第三方 token 等敏感参数），仅记录 key 与长度
        log.info("[系统配置] 更新 key={}, valueLength={}", key, value != null ? value.length() : 0);
    }
}
