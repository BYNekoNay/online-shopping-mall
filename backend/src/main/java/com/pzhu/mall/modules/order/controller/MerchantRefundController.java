package com.pzhu.mall.modules.order.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.modules.order.entity.Refund;
import com.pzhu.mall.modules.order.mapper.RefundMapper;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.order.service.RefundService;
import com.pzhu.mall.modules.order.vo.RefundVO;
import com.pzhu.mall.modules.shop.service.ShopService;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import javax.validation.constraints.NotNull;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 商家端退款/售后控制器。
 */
@Tag(name = "商家-退款管理")
@RestController
@RequestMapping("/api/merchant/refunds")
@RequireRole(2)
public class MerchantRefundController {

    @Resource
    private RefundService refundService;

    @Resource
    private ShopService shopService;

    @Resource
    private RefundMapper refundMapper;

    @Resource
    private OrderMapper orderMapper;

    @Operation(summary = "店铺退款列表（分页）")
    @GetMapping
    public Result<PageResult<RefundVO>> list(
            @RequestParam(defaultValue = "1") Integer pageNum,
            @RequestParam(defaultValue = "10") Integer pageSize) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdForFulfillmentOrThrow(userId);

        // 第6批 P1-5：店铺订单 ID 使用显式 SQL（含买家已软删订单），避免对账/退款记录丢失
        List<Long> orderIds = orderMapper.selectOrderIdsByShopIdIncludeDeleted(shopId);
        if (orderIds == null) {
            orderIds = List.of();
        }

        // 第7批 P2-3：分页参数钳制，避免负数/超大 pageSize 触发异常或慢查询
        int safePageNum = com.pzhu.mall.common.util.SqlLikeUtils.safePageNum(pageNum);
        int safePageSize = com.pzhu.mall.common.util.SqlLikeUtils.safePageSize(pageSize, 10);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Refund> page =
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(safePageNum, safePageSize);
        if (orderIds.isEmpty()) {
            // 店铺无订单，直接返回空分页，避免空 IN 导致全表扫描
            return Result.success(new PageResult<>(0L, safePageNum, safePageSize, 0L, List.of()));
        }

        var refundQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>();
        refundQw.in(Refund::getOrderId, orderIds)
              .orderByDesc(Refund::getCreateTime);
        List<Refund> pageResult = refundMapper.selectPage(page, refundQw).getRecords();

        List<RefundVO> filtered = pageResult.stream()
            .map(refundService::toVO)
            .collect(Collectors.toList());

        return Result.success(new PageResult<>(page.getTotal(), safePageNum, safePageSize, page.getPages(), filtered));
    }

    @Operation(summary = "审核退款")
    @PutMapping("/{id}/audit")
    public Result<Void> audit(@PathVariable Long id, @Validated @RequestBody AuditDTO dto) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdForFulfillmentOrThrow(userId);
        refundService.audit(id, dto.getApproved(), dto.getHandleRemark(), shopId);
        return Result.success();
    }

    public static class AuditDTO {
        @NotNull(message = "approved 不能为空")
        private Boolean approved;
        @javax.validation.constraints.Size(max = 255, message = "审核备注最长255字符")
        private String handleRemark;

        public Boolean getApproved() { return approved; }
        public void setApproved(Boolean approved) { this.approved = approved; }
        public String getHandleRemark() { return handleRemark; }
        public void setHandleRemark(String handleRemark) { this.handleRemark = handleRemark; }
    }
}
