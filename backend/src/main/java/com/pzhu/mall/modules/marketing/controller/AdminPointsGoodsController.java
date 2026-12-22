package com.pzhu.mall.modules.marketing.controller;

import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.marketing.dto.PointsGoodsSaveDTO;
import com.pzhu.mall.modules.marketing.entity.PointsGoods;
import com.pzhu.mall.modules.admin.service.OperationLogService;
import com.pzhu.mall.modules.marketing.service.PointsExchangeService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;

/**
 * 管理员端积分商城商品管理（C-1）。
 */
@Tag(name = "管理员-积分商城")
@RestController
@RequestMapping("/api/admin/points-goods")
@RequireRole(3)
public class AdminPointsGoodsController {

    @Resource
    private PointsExchangeService pointsExchangeService;

    @Resource
    private OperationLogService operationLogService;

    @Resource
    private com.pzhu.mall.common.idempotency.IdempotencyService idempotencyService;

    @Operation(summary = "兑换商品列表（管理端）")
    @GetMapping
    public Result<PageResult<PointsGoods>> list(@RequestParam(defaultValue = "1") Integer pageNum,
                                                @RequestParam(defaultValue = "10") Integer pageSize) {
        return Result.success(pointsExchangeService.adminList(pageNum, pageSize));
    }

    @Operation(summary = "创建兑换商品")
    @PostMapping
    public Result<Void> create(@Validated @RequestBody PointsGoodsSaveDTO dto) {
        Long uid = LoginUserContext.getCurrentUserId();
        if (idempotencyService != null) idempotencyService.check("points-goods", uid);
        boolean ok = false;
        try {
            // 审计修复（P1-12）：白名单 DTO，禁止客户端写入 id / isDeleted
            pointsExchangeService.create(dto.toEntity());
            ok = true;
        } finally {
            if (!ok && idempotencyService != null) idempotencyService.release("points-goods", uid);
        }
        operationLogService.record(uid, "创建积分商品", dto.getName());
        return Result.success();
    }

    @Operation(summary = "更新兑换商品")
    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @Validated @RequestBody PointsGoodsSaveDTO dto) {
        PointsGoods goods = dto.toEntity();
        goods.setId(id); // id 仅取路径参数
        pointsExchangeService.update(goods);
        operationLogService.record(LoginUserContext.getCurrentUserId(), "更新积分商品", "积分商品#" + id);
        return Result.success();
    }

    @Operation(summary = "调整兑换商品库存（增量）")
    @PutMapping("/{id}/stock")
    public Result<Void> adjustStock(@PathVariable Long id,
                                    @Validated @RequestBody com.pzhu.mall.modules.marketing.dto.PointsStockAdjustDTO dto) {
        pointsExchangeService.adjustStock(id, dto.getDelta());
        operationLogService.record(LoginUserContext.getCurrentUserId(), "调整积分商品库存",
                "积分商品#" + id + " delta=" + dto.getDelta());
        return Result.success();
    }

    @Operation(summary = "删除兑换商品（软删）")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        pointsExchangeService.delete(id);
        operationLogService.record(LoginUserContext.getCurrentUserId(), "删除积分商品", "积分商品#" + id);
        return Result.success();
    }
}
