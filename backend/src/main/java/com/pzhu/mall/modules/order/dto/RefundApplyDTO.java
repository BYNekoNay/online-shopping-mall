package com.pzhu.mall.modules.order.dto;

import java.math.BigDecimal;

import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.Digits;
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
    // 审计修复（P1-13）：refund.reason 为 VARCHAR(255) NOT NULL，
    // 原实现仅 @Size(max=500)：既允许空值（DB 报错 500），又允许超长（Data too long）
    @javax.validation.constraints.NotBlank(message = "退款原因不能为空")
    @javax.validation.constraints.Size(max = 255, message = "退款原因最长255字符")
    private String reason;
    @NotNull(message = "退款金额不能为空")
    @DecimalMin(value = "0.01", message = "退款金额必须大于0")
    // L-06 修复：退款金额最多 2 位小数（与 DECIMAL(10,2) 落库精度一致），超精度在入口拒绝；
    // 服务层另有等价校验兜底非 Controller 调用方
    @Digits(integer = 8, fraction = 2, message = "退款金额最多保留2位小数")
    private BigDecimal amount;
    /** #16：行级退款数量（不传默认退该行剩余全部数量；整单退款忽略） */
    @Min(value = 1, message = "退款数量必须大于0")
    private Integer quantity;

    public Integer getQuantity() { return quantity; }
    public void setQuantity(Integer quantity) { this.quantity = quantity; }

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
