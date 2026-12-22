package com.pzhu.mall.modules.order.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 退款申请实体（对应 refund 表）。
 */
public class Refund {

    private Long id;
    private Long orderId;
    private Long orderItemId;
    private Integer type;
    private String reason;
    private BigDecimal amount;
    /** #16：行级退款数量（为空/整单表示整单） */
    private Integer quantity;
    private Integer status;
    private String handleRemark;
    /**
     * 审计修复（P1-9）：申请退款前的订单状态，审核拒绝时据此还原。
     * <p>orders 表没有 ship_time / complete_time 等时间戳可直接推导原状态，
     * 因此在申请时快照记录，避免拒绝后订单被永久卡在"退款中(6)"。</p>
     */
    private Integer prevOrderStatus;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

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
    public Integer getPrevOrderStatus() { return prevOrderStatus; }
    public void setPrevOrderStatus(Integer prevOrderStatus) { this.prevOrderStatus = prevOrderStatus; }
    public LocalDateTime getCreateTime() { return createTime; }
    public void setCreateTime(LocalDateTime createTime) { this.createTime = createTime; }
    public LocalDateTime getUpdateTime() { return updateTime; }
    public void setUpdateTime(LocalDateTime updateTime) { this.updateTime = updateTime; }
}
