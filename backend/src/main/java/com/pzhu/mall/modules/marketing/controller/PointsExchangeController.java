package com.pzhu.mall.modules.marketing.controller;

import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.marketing.entity.PointsExchangeLog;
import com.pzhu.mall.modules.marketing.entity.PointsGoods;
import com.pzhu.mall.modules.marketing.service.PointsExchangeService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import javax.validation.constraints.NotNull;
import java.util.List;

/**
 * 积分商城控制器（C-1 积分兑换商品）。
 */
@Tag(name = "积分商城")
@RestController
@RequestMapping("/api/points")
public class PointsExchangeController {

    @Resource
    private PointsExchangeService pointsExchangeService;

    @Operation(summary = "兑换商品列表（消费者）")
    @GetMapping("/goods")
    public Result<PageResult<PointsGoods>> goods(@RequestParam(defaultValue = "1") Integer pageNum,
                                                 @RequestParam(defaultValue = "10") Integer pageSize) {
        return Result.success(pointsExchangeService.listGoods(pageNum, pageSize));
    }

    @Operation(summary = "兑换商品（需登录）")
    @PostMapping("/exchange")
    // 审计修复（P2）：积分兑换仅面向消费者（role=1），防止商家/管理员账号消耗积分或绕过角色边界
    @RequireRole(1)
    public Result<Void> exchange(@Validated @RequestBody ExchangeDTO dto) {
        Long userId = LoginUserContext.getCurrentUserId();
        // F-13 修复：透传客户端幂等 requestId，防双击/超时重试重复扣积分
        pointsExchangeService.exchange(userId, dto.getGoodsId(),
                dto.getQuantity() == null ? 1 : dto.getQuantity(), dto.getRequestId());
        return Result.success();
    }

    @Operation(summary = "我的兑换记录（需登录）")
    @GetMapping("/exchange-logs")
    // 第9批 P1：与 exchange 保持一致，仅消费者角色可访问
    @RequireRole(1)
    public Result<List<PointsExchangeLog>> myLogs(@RequestParam(defaultValue = "10") Integer limit) {
        Long userId = LoginUserContext.getCurrentUserId();
        return Result.success(pointsExchangeService.listMyLogs(userId, limit));
    }

    public static class ExchangeDTO {
        @NotNull(message = "商品ID不能为空")
        private Long goodsId;
        private Integer quantity;
        // #25 N-06：requestId 必填，服务端强制幂等
        @javax.validation.constraints.NotBlank(message = "requestId 不能为空")
        @javax.validation.constraints.Size(max = 64, message = "requestId 最长64字符")
        private String requestId;
        public Long getGoodsId() { return goodsId; }
        public void setGoodsId(Long goodsId) { this.goodsId = goodsId; }
        public Integer getQuantity() { return quantity; }
        public void setQuantity(Integer quantity) { this.quantity = quantity; }
        public String getRequestId() { return requestId; }
        public void setRequestId(String requestId) { this.requestId = requestId; }
    }
}
