package com.pzhu.mall.modules.behavior.dto;

/**
 * 行为记录 DTO。
 */
public class BehaviorRecordDTO {

    private Long userId;
    @javax.validation.constraints.NotNull(message = "商品ID不能为空")
    private Long productId;
    @javax.validation.constraints.NotNull(message = "行为类型不能为空")
    @javax.validation.constraints.Min(value = 1, message = "行为类型不合法")
    @javax.validation.constraints.Max(value = 4, message = "行为类型不合法")
    private Integer behaviorType;

    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Long getProductId() { return productId; }
    public void setProductId(Long productId) { this.productId = productId; }
    public Integer getBehaviorType() { return behaviorType; }
    public void setBehaviorType(Integer behaviorType) { this.behaviorType = behaviorType; }
}
