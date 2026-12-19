package com.pzhu.mall.modules.logistics.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.admin.service.OperationLogService;
import com.pzhu.mall.modules.logistics.dto.LogisticsCompanySaveDTO;
import com.pzhu.mall.modules.logistics.entity.LogisticsCompany;
import com.pzhu.mall.modules.logistics.service.LogisticsCompanyService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.List;

/**
 * 物流公司字典控制器（C-4）。
 */
@Tag(name = "物流公司字典")
@RestController
@RequestMapping("/api/admin/logistics-companies")
@RequireRole(3)
public class AdminLogisticsCompanyController {

    @Resource
    private LogisticsCompanyService logisticsCompanyService;

    @Resource
    private OperationLogService operationLogService;

    @Operation(summary = "物流公司列表（管理端）")
    @GetMapping
    public Result<List<LogisticsCompany>> list() {
        return Result.success(logisticsCompanyService.adminList());
    }

    @Operation(summary = "新增物流公司")
    @PostMapping
    public Result<Void> create(@Validated @RequestBody LogisticsCompanySaveDTO dto) {
        // 第9批 P1：白名单 DTO 防止绑定 createTime 等服务端字段
        LogisticsCompany company = dto.toEntity();
        logisticsCompanyService.create(company);
        operationLogService.record(LoginUserContext.getCurrentUserId(), "新增物流公司",
                company.getName() + "(" + company.getCode() + ")");
        return Result.success();
    }

    @Operation(summary = "更新物流公司")
    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @Validated @RequestBody LogisticsCompanySaveDTO dto) {
        LogisticsCompany company = dto.toEntity();
        company.setId(id);
        logisticsCompanyService.update(company);
        operationLogService.record(LoginUserContext.getCurrentUserId(), "更新物流公司",
                id + ":" + company.getName());
        return Result.success();
    }

    @Operation(summary = "删除物流公司")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        logisticsCompanyService.delete(id);
        operationLogService.record(LoginUserContext.getCurrentUserId(), "删除物流公司", "物流公司#" + id);
        return Result.success();
    }
}