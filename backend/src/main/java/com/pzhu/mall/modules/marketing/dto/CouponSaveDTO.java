package com.pzhu.mall.modules.marketing.dto;

import com.pzhu.mall.modules.marketing.entity.Coupon;

import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;
import java.time.LocalDateTime;

/**
 * 管理端优惠券保存入参（白名单 DTO）。
 *
 * <p>审计修复（P1-12）：原 {@code @RequestBody Coupon} 直接绑定实体，调用方可越权写入
 * {@code id}（覆盖他人券）、{@code isDeleted}（软删复活）、{@code receivedCount}（伪造已领数量，
 * 使库存校验失效）等敏感字段。改为白名单 DTO，仅允许业务字段入参。</p>
 */
public class CouponSaveDTO {

    @NotBlank(message = "优惠券名称不能为空")
    @Size(max = 50, message = "优惠券名称最长50字符")
    private String name;

    /** 1=新人券 2=满减券 3=品类券 4=店铺券 */
    @NotNull(message = "优惠券类型不能为空")
    @Min(value = 1, message = "优惠券类型仅支持 1~4")
    @Max(value = 4, message = "优惠券类型仅支持 1~4")
    private Integer type;

    /** 店铺券/品类券所属店铺（平台券可为空） */
    private Long shopId;

    /** 优惠规则 JSON，如 {"threshold":100,"discount":20} */
    @NotBlank(message = "优惠规则 discount_rule 不能为空")
    @Size(max = 500, message = "优惠规则最长500字符")
    private String discountRule;

    @NotNull(message = "有效期开始时间不能为空")
    private LocalDateTime validFrom;

    @NotNull(message = "有效期结束时间不能为空")
    private LocalDateTime validTo;

    @NotNull(message = "库存不能为空")
    @Min(value = 0, message = "库存不能为负数")
    private Integer stock;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Integer getType() { return type; }
    public void setType(Integer type) { this.type = type; }
    public Long getShopId() { return shopId; }
    public void setShopId(Long shopId) { this.shopId = shopId; }
    public String getDiscountRule() { return discountRule; }
    public void setDiscountRule(String discountRule) { this.discountRule = discountRule; }
    public LocalDateTime getValidFrom() { return validFrom; }
    public void setValidFrom(LocalDateTime validFrom) { this.validFrom = validFrom; }
    public LocalDateTime getValidTo() { return validTo; }
    public void setValidTo(LocalDateTime validTo) { this.validTo = validTo; }
    public Integer getStock() { return stock; }
    public void setStock(Integer stock) { this.stock = stock; }

    /**
     * 转实体：仅拷贝白名单字段，id / isDeleted / receivedCount / createTime 一律不接收。
     */
    public Coupon toEntity() {
        Coupon coupon = new Coupon();
        coupon.setName(name);
        coupon.setType(type);
        coupon.setShopId(shopId);
        coupon.setDiscountRule(discountRule);
        coupon.setValidFrom(validFrom);
        coupon.setValidTo(validTo);
        coupon.setStock(stock);
        return coupon;
    }
}
