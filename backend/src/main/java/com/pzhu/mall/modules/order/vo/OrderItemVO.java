package com.pzhu.mall.modules.order.vo;

import java.math.BigDecimal;

/**
 * 订单明细响应 VO。
 */
public class OrderItemVO {

    private Long id;
    private Long productId;
    private Long skuId;
    private String productName;
    private String productImage;
    private BigDecimal price;
    private Integer quantity;
    private Integer isGift;
    /**
     * SKU 规格描述（由 order_item.sku_id 关联 sku.spec_json 回填）。
     * 审计修复（P1-6）：订单明细此前无规格字段，前端只能绑定不存在的 skuName/specText，
     * 商家与消费者详情页的"规格"列恒为 undefined。
     */
    private String specText;
    /** 该订单项是否已评价（订单详情由 OrderService 批量查 review 表回填，消除前端 N+1 探测） */
    private Boolean reviewed;
    /** #16：该行剩余可退金额上限（按订单实付分摊并含尾差逻辑），前端退款弹窗直接使用 */
    private java.math.BigDecimal refundableAmount;
    /** #18：该行是否已全部退款 */
    private Boolean refunded;
    /** #16：该行已审核通过的退款数量 / 剩余可退数量（详情接口回填，列表接口可为 null） */
    private Integer refundedQuantity;
    private Integer remainingQuantity;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getProductId() { return productId; }
    public void setProductId(Long productId) { this.productId = productId; }
    public Long getSkuId() { return skuId; }
    public void setSkuId(Long skuId) { this.skuId = skuId; }
    public String getProductName() { return productName; }
    public void setProductName(String productName) { this.productName = productName; }
    public String getProductImage() { return productImage; }
    public void setProductImage(String productImage) { this.productImage = productImage; }
    public BigDecimal getPrice() { return price; }
    public void setPrice(BigDecimal price) { this.price = price; }
    public Integer getQuantity() { return quantity; }
    public void setQuantity(Integer quantity) { this.quantity = quantity; }
    public Integer getIsGift() { return isGift; }
    public void setIsGift(Integer isGift) { this.isGift = isGift; }
    public String getSpecText() { return specText; }
    public void setSpecText(String specText) { this.specText = specText; }
    public Boolean getReviewed() { return reviewed; }
    public void setReviewed(Boolean reviewed) { this.reviewed = reviewed; }
    public Boolean getRefunded() { return refunded; }
    public void setRefunded(Boolean refunded) { this.refunded = refunded; }
    public java.math.BigDecimal getRefundableAmount() { return refundableAmount; }
    public void setRefundableAmount(java.math.BigDecimal refundableAmount) { this.refundableAmount = refundableAmount; }
    public Integer getRefundedQuantity() { return refundedQuantity; }
    public void setRefundedQuantity(Integer refundedQuantity) { this.refundedQuantity = refundedQuantity; }
    public Integer getRemainingQuantity() { return remainingQuantity; }
    public void setRemainingQuantity(Integer remainingQuantity) { this.remainingQuantity = remainingQuantity; }
}
