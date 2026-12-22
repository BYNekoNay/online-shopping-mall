package com.pzhu.mall.modules.order.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.order.service.OrderService;
import com.pzhu.mall.modules.order.vo.OrderVO;
import com.pzhu.mall.modules.shop.service.ShopService;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;
import java.util.List;

/**
 * 商家端订单控制器。
 */
@Tag(name = "商家-订单管理")
@RestController
@RequestMapping("/api/merchant/orders")
@RequireRole(2)
public class MerchantOrderController {

    @Resource
    private OrderService orderService;

    @Resource
    private ShopService shopService;

    @Operation(summary = "店铺订单列表")
    @GetMapping
    public Result<com.pzhu.mall.common.result.PageResult<OrderVO>> list(
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) Integer pageNum,
            @RequestParam(required = false) Integer pageSize) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdForFulfillmentOrThrow(userId);
        int safePageNum = (pageNum == null || pageNum < 1) ? 1 : pageNum;
        int safePageSize = (pageSize == null || pageSize <= 0) ? 50 : Math.min(pageSize, 100);
        java.util.List<OrderVO> records = orderService.listByMerchant(shopId, status, safePageNum, safePageSize);
        long total = orderService.countByMerchant(shopId, status);
        long pages = (total + safePageSize - 1) / safePageSize;
        return Result.success(new com.pzhu.mall.common.result.PageResult<>(
                total, safePageNum, safePageSize, pages, records));
    }

    @Operation(summary = "订单详情")
    @GetMapping("/{id}")
    public Result<OrderVO> detail(@PathVariable Long id) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdForFulfillmentOrThrow(userId);
        OrderVO order = orderService.getMerchantOrderDetail(id, shopId);
        return Result.success(order);
    }

    @Operation(summary = "发货")
    @PutMapping("/{id}/ship")
    public Result<Void> ship(@PathVariable Long id, @Validated @RequestBody ShipDTO dto) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdForFulfillmentOrThrow(userId);
        orderService.ship(id, dto.getLogisticsCompany(), dto.getTrackingNo(), shopId);
        return Result.success();
    }

    public static class ShipDTO {
        @NotBlank(message = "物流公司不能为空")
        @Size(max = 50, message = "物流公司最长50字符")
        private String logisticsCompany;
        @NotBlank(message = "物流单号不能为空")
        @Size(max = 50, message = "物流单号最长50字符")
        private String trackingNo;
        public String getLogisticsCompany() { return logisticsCompany; }
        public void setLogisticsCompany(String logisticsCompany) { this.logisticsCompany = logisticsCompany; }
        public String getTrackingNo() { return trackingNo; }
        public void setTrackingNo(String trackingNo) { this.trackingNo = trackingNo; }
    }
}
