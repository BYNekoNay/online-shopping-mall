package com.pzhu.mall.modules.order.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.order.dto.CreateOrderDTO;
import com.pzhu.mall.modules.order.dto.RefundApplyDTO;
import com.pzhu.mall.modules.order.service.OrderService;
import com.pzhu.mall.modules.order.vo.OrderVO;
import com.pzhu.mall.modules.order.vo.PayVO;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.List;

/**
 * 订单控制器。
 */
@Tag(name = "订单")
@RestController
@RequestMapping("/api/orders")
@RequireRole(1)
public class OrderController {

    @Resource
    private OrderService orderService;

    @Resource
    private com.pzhu.mall.modules.order.service.RefundService refundService;

    @Operation(summary = "提交订单")
    @PostMapping
    public Result<List<OrderVO>> create(@Validated @RequestBody CreateOrderDTO dto) {
        OrderService.CreateOrderResult result = orderService.createOrderWithWarnings(dto);
        if (result.isPartialFailure()) {
            // #13 F-08：部分店铺下单失败不再静默返回 success，通过 message 明示失败店铺
            return Result.success(result.getOrders(),
                    "部分店铺下单失败：" + String.join("；", result.getFailedShops()));
        }
        return Result.success(result.getOrders());
    }

    @Operation(summary = "订单列表")
    @GetMapping
    public Result<List<OrderVO>> list(@RequestParam(required = false) Integer pageNum,
                                      @RequestParam(required = false) Integer pageSize,
                                      @RequestParam(required = false) Integer status) {
        // O-07 修复：支持分页参数（可选，缺省返回全量兼容既有前端）
        // FRONT-02 修复：新增 status 参数按订单状态过滤（前端订单列表 tab 筛选此前恒失效）
        return Result.success(orderService.listByUser(pageNum, pageSize, status));
    }

    @Operation(summary = "订单详情")
    @GetMapping("/{id}")
    public Result<OrderVO> detail(@PathVariable Long id) {
        return Result.success(orderService.getDetail(id));
    }

    @Operation(summary = "取消订单")
    @PutMapping("/{id}/cancel")
    public Result<Void> cancel(@PathVariable Long id) {
        orderService.cancelOrder(id);
        return Result.success();
    }

    @Operation(summary = "删除订单（B-1，仅已取消/已退款）")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        orderService.deleteOrder(userId, id);
        return Result.success();
    }

    @Operation(summary = "确认收货")
    @PutMapping("/{id}/confirm")
    public Result<Void> confirm(@PathVariable Long id) {
        orderService.confirmReceive(id);
        return Result.success();
    }

    @Operation(summary = "支付订单（模拟）")
    @PostMapping("/{id}/pay")
    public Result<PayVO> pay(@PathVariable Long id, @RequestBody PayDTO dto) {
        // 审计修复（P2）：使用服务层返回的真实支付流水号（payment.pay_no），不再伪造
        String payNo = orderService.pay(id, dto.getPayType());
        PayVO vo = new PayVO();
        vo.setPaySuccess(true);
        vo.setPayNo(payNo);
        return Result.success(vo);
    }

    @Operation(summary = "评价订单项")
    @PostMapping("/{orderItemId}/review")
    public Result<Void> review(@PathVariable Long orderItemId, @Validated @RequestBody ReviewDTO dto) {
        orderService.review(orderItemId, dto.getRating(), dto.getContent());
        return Result.success();
    }

    public static class PayDTO {
        private Integer payType;
        public Integer getPayType() { return payType; }
        public void setPayType(Integer payType) { this.payType = payType; }
    }

    public static class ReviewDTO {
        @javax.validation.constraints.NotNull(message = "评分不能为空")
        @javax.validation.constraints.Min(value = 1, message = "评分必须在 1~5 之间")
        @javax.validation.constraints.Max(value = 5, message = "评分必须在 1~5 之间")
        private Integer rating;

        /** 审计修复（P1-11）：评价内容长度校验（review.content VARCHAR(1000)） */
        @javax.validation.constraints.Size(max = 1000, message = "评价内容最长1000字符")
        private String content;

        public Integer getRating() { return rating; }
        public void setRating(Integer rating) { this.rating = rating; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
    }

    @Operation(summary = "申请退款")
    @PostMapping("/{orderId}/refund")
    public Result<Void> refund(@PathVariable Long orderId, @Validated @RequestBody RefundApplyDTO dto) {
        dto.setOrderId(orderId);
        refundService.apply(dto);
        return Result.success();
    }
}
