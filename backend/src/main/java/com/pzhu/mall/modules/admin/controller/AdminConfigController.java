package com.pzhu.mall.modules.admin.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.admin.entity.SystemConfig;
import com.pzhu.mall.modules.admin.service.SystemConfigService;
import com.pzhu.mall.modules.admin.service.OperationLogService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;

/**
 * 管理员端系统参数配置控制器。
 */
@Tag(name = "管理员-系统配置")
@RestController
@RequestMapping("/api/admin/system/config")
@RequireRole(3)
public class AdminConfigController {

    @Resource
    private SystemConfigService systemConfigService;

    @Resource
    private OperationLogService operationLogService;

    @Operation(summary = "获取指定配置")
    @GetMapping("/{key}")
    public Result<String> get(@PathVariable String key) {
        validateKey(key);
        // 第10批 P0：单 key 接口同样脱敏敏感配置，内部服务读取走未脱敏 get()
        String value = systemConfigService.getMasked(key);
        return Result.success(value);
    }

    private static void validateKey(String key) {
        if (key == null || !key.matches("^[a-z][a-z0-9_.]{1,63}$")) {
            throw new com.pzhu.mall.common.exception.BusinessException(
                    com.pzhu.mall.common.enums.ErrorCode.PARAM_ERROR, "配置 key 格式不合法");
        }
    }

    @Operation(summary = "获取全部配置")
    @GetMapping
    public Result<?> list() {
        return Result.success(systemConfigService.getAll());
    }

    @Operation(summary = "更新配置（upsert）")
    @PutMapping("/{key}")
    public Result<Void> update(@PathVariable String key, @org.springframework.validation.annotation.Validated @RequestBody ConfigDTO dto) {
        // 安全修复：配置 key 仅允许小写字母/数字/下划线/点（且以字母开头、总长 2~64），
        // 防止注入特殊字符用于日志伪造或路径/缓存键污染
        validateKey(key);
        if (dto.getValue() != null && dto.getValue().length() > 500) {
            throw new com.pzhu.mall.common.exception.BusinessException(
                    com.pzhu.mall.common.enums.ErrorCode.PARAM_ERROR, "配置值最长500字符");
        }
        systemConfigService.upsert(key, dto.getValue(), dto.getDescription());
        Long operatorId = LoginUserContext.getCurrentUserId();
        operationLogService.record(operatorId, "更新系统配置:" + key, "系统配置#" + key);
        return Result.success();
    }

    public static class ConfigDTO {
        @javax.validation.constraints.Size(max = 500, message = "配置值最长500字符")
        private String value;
        @javax.validation.constraints.Size(max = 200, message = "描述最长200字符")
        private String description;
        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
    }
}
