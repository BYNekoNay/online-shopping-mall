package com.pzhu.mall.modules.marketing.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.admin.service.OperationLogService;
import com.pzhu.mall.modules.marketing.dto.PromotionSaveDTO;
import com.pzhu.mall.modules.marketing.entity.Promotion;
import com.pzhu.mall.modules.marketing.service.PromotionService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.List;

/**
 * 促销活动管理端控制器。
 */
@Tag(name = "促销活动（管理端）")
@RestController
@RequestMapping("/api/admin/promotions")
@RequireRole(3)
public class AdminPromotionController {

    @Resource
    private PromotionService promotionService;

    @Resource
    private OperationLogService operationLogService;

    @Resource
    private com.pzhu.mall.common.idempotency.IdempotencyService idempotencyService;

    @Operation(summary = "促销活动列表（管理端）")
    @GetMapping
    public Result<List<Promotion>> list() {
        List<Promotion> promotions = promotionService.listAll();
        return Result.success(promotions);
    }

    @Operation(summary = "创建促销活动")
    @PostMapping
    public Result<Void> create(@Validated @RequestBody PromotionSaveDTO dto) {
        Long uid = LoginUserContext.getCurrentUserId();
        if (idempotencyService != null) idempotencyService.check("promotion", uid);
        boolean ok = false;
        try {
            // 审计修复（P1-12）：白名单 DTO，禁止客户端写入 id / isDeleted
            promotionService.create(dto.toEntity());
            ok = true;
        } finally {
            if (!ok && idempotencyService != null) idempotencyService.release("promotion", uid);
        }
        operationLogService.record(uid, "创建促销活动", dto.getName());
        return Result.success();
    }

    @Operation(summary = "更新促销活动")
    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @Validated @RequestBody PromotionSaveDTO dto) {
        Promotion promotion = dto.toEntity();
        promotion.setId(id); // id 仅取路径参数
        promotionService.update(promotion);
        operationLogService.record(LoginUserContext.getCurrentUserId(), "更新促销活动", "促销活动#" + id);
        return Result.success();
    }

    @Operation(summary = "下线促销活动")
    @PutMapping("/{id}/offline")
    public Result<Void> offline(@PathVariable Long id) {
        promotionService.offline(id);
        operationLogService.record(LoginUserContext.getCurrentUserId(), "下线促销活动", "促销活动#" + id);
        return Result.success();
    }

    @Operation(summary = "删除促销活动")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        promotionService.delete(id);
        operationLogService.record(LoginUserContext.getCurrentUserId(), "删除促销活动", "促销活动#" + id);
        return Result.success();
    }
}
