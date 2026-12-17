package com.pzhu.mall.modules.order.dto;

import java.math.BigDecimal;

import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;

/**
 * 退款申请 DTO。
 */
public class RefundApplyDTO {

    // orderId 由路径参数 /orders/{orderId}/refund 提供并在 Controller 中回填，请求体可不传
    private Long orderId;
    private Long orderItemId;
    @Min(value = 1, message = "退款类型不合法")
    @Max(value = 2, message = "退款类型不合法")
    private Integer type;
    @Size(max = 500, message = "退款原因最长500字符")
    private String reason;
    @NotNull(message = "退款金额不能为空")
    @DecimalMin(value = "0.01", message = "退款金额必须大于0")
    private BigDecimal amount;

    public Long getOrderId() { return orderId; }
    public void setOrderId(Long orderId) { this.orderId = orderId; }
    public Long getOrderItemId() { return orderItemId; }
    public void setOrderItemId(Long orderItemId) { this.orderItemId = orderItemId; }
    public Integer getType() { return type; }
    public void setType(Integer type) { this.type = type; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }
}
