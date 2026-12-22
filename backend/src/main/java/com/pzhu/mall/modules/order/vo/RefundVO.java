package com.pzhu.mall.modules.order.vo;

import java.math.BigDecimal;

/**
 * 退款响应 VO。
 */
public class RefundVO {

    private Long id;
    private Long orderId;
    private Long orderItemId;
    private Integer type;
    private String reason;
    private BigDecimal amount;
    private Integer quantity;
    private Integer status;
    private String handleRemark;
    private java.time.LocalDateTime createTime;
    /** #23：商家审核展示用订单/商品快照信息（不依赖当前商品是否仍存在） */
    private String orderNo;
    private String productName;
    private String productImage;
    private String specText;
    private String typeText;
    private Integer orderItemQuantity;
    private BigDecimal orderPayAmount;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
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
    public Integer getQuantity() { return quantity; }
    public void setQuantity(Integer quantity) { this.quantity = quantity; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }
    public String getHandleRemark() { return handleRemark; }
    public void setHandleRemark(String handleRemark) { this.handleRemark = handleRemark; }
    public java.time.LocalDateTime getCreateTime() { return createTime; }
    public void setCreateTime(java.time.LocalDateTime createTime) { this.createTime = createTime; }
    public String getOrderNo() { return orderNo; }
    public void setOrderNo(String orderNo) { this.orderNo = orderNo; }
    public String getProductName() { return productName; }
    public void setProductName(String productName) { this.productName = productName; }
    public String getProductImage() { return productImage; }
    public void setProductImage(String productImage) { this.productImage = productImage; }
    public String getSpecText() { return specText; }
    public void setSpecText(String specText) { this.specText = specText; }
    public String getTypeText() { return typeText; }
    public void setTypeText(String typeText) { this.typeText = typeText; }
    public Integer getOrderItemQuantity() { return orderItemQuantity; }
    public void setOrderItemQuantity(Integer orderItemQuantity) { this.orderItemQuantity = orderItemQuantity; }
    public BigDecimal getOrderPayAmount() { return orderPayAmount; }
    public void setOrderPayAmount(BigDecimal orderPayAmount) { this.orderPayAmount = orderPayAmount; }
}
