package com.pzhu.mall.modules.order.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * 创建订单请求 DTO。
 */
public class CreateOrderDTO {

    /**
     * 幂等请求 ID（前端生成 UUID）。
     */
    @javax.validation.constraints.Size(max = 64, message = "requestId 最长64字符")
    private String requestId;

    /**
     * 收货地址 ID。
     */
    private Long addressId;

    /**
     * 购物车项 ID 列表（与 productItems 二选一）。
     */
    private List<Long> cartItemIds;

    /**
     * 直接购买的商品项（与 cartItemIds 二选一）。
     */
    @javax.validation.Valid
    private List<ProductItemDTO> productItems;

    /**
     * 用户优惠券记录 ID（UserCoupon 表主键，可选）。
     */
    private Long userCouponId;

    /**
     * 是否使用积分抵扣。
     */
    private Boolean usePoints;

    /**
     * 用户备注。
     * <p>审计修复（P1-8）：收紧为 255，与 orders.remark VARCHAR(255) 对齐，
     * 避免超长备注触发 Data too long 500。</p>
     */
    @javax.validation.constraints.Size(max = 255, message = "备注最长255字符")
    private String remark;

    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public Long getAddressId() { return addressId; }
    public void setAddressId(Long addressId) { this.addressId = addressId; }
    public List<Long> getCartItemIds() { return cartItemIds; }
    public void setCartItemIds(List<Long> cartItemIds) { this.cartItemIds = cartItemIds; }
    public List<ProductItemDTO> getProductItems() { return productItems; }
    public void setProductItems(List<ProductItemDTO> productItems) { this.productItems = productItems; }
    public Long getUserCouponId() { return userCouponId; }
    public void setUserCouponId(Long userCouponId) { this.userCouponId = userCouponId; }
    public Boolean getUsePoints() { return usePoints; }
    public void setUsePoints(Boolean usePoints) { this.usePoints = usePoints; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
}
