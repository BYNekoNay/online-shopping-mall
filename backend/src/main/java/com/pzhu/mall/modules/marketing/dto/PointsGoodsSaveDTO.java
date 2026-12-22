package com.pzhu.mall.modules.marketing.dto;

import com.pzhu.mall.modules.marketing.entity.PointsGoods;

import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;

/**
 * 管理端积分兑换商品保存入参（白名单 DTO）。
 *
 * <p>审计修复（P1-12）：原 {@code @RequestBody PointsGoods} 直接绑定实体，调用方可写入
 * {@code id} / {@code isDeleted} 等敏感字段（软删复活、覆盖他人商品）。改为白名单 DTO，
 * 并补充 image / description 长度校验（对应列长度上限 500）。</p>
 */
public class PointsGoodsSaveDTO {

    @NotBlank(message = "商品名称不能为空")
    @Size(max = 100, message = "商品名称最长100字符")
    private String name;

    /** 商品图片 URL（≤500，与 points_goods.image 列长度一致） */
    @Size(max = 500, message = "商品图片地址最长500字符")
    private String image;

    @NotNull(message = "所需积分不能为空")
    @Min(value = 1, message = "所需积分必须大于0")
    private Integer pointsCost;

    /** 初始库存（仅新建必填；编辑更新忽略该字段，库存调整走 /stock 增量接口） */
    @Min(value = 0, message = "库存不能为负数")
    private Integer stock;

    /** 商品描述（≤500，与 points_goods.description 列长度一致） */
    @Size(max = 500, message = "商品描述最长500字符")
    private String description;

    /** 1=上架 0=下架（缺省由服务层置 1） */
    @Min(value = 0, message = "状态仅支持 0/1")
    @Max(value = 1, message = "状态仅支持 0/1")
    private Integer status;

    /** 1=实物 2=优惠券（缺省 1） */
    @Min(value = 1, message = "商品类型仅支持 1/2")
    @Max(value = 2, message = "商品类型仅支持 1/2")
    private Integer goodsType;

    /** 优惠券类商品绑定的优惠券 ID */
    private Long couponId;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getImage() { return image; }
    public void setImage(String image) { this.image = image; }
    public Integer getPointsCost() { return pointsCost; }
    public void setPointsCost(Integer pointsCost) { this.pointsCost = pointsCost; }
    public Integer getStock() { return stock; }
    public void setStock(Integer stock) { this.stock = stock; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }
    public Integer getGoodsType() { return goodsType; }
    public void setGoodsType(Integer goodsType) { this.goodsType = goodsType; }
    public Long getCouponId() { return couponId; }
    public void setCouponId(Long couponId) { this.couponId = couponId; }

    /**
     * 转实体：仅拷贝白名单字段，id / isDeleted / createTime 一律不接收。
     */
    public PointsGoods toEntity() {
        PointsGoods g = new PointsGoods();
        g.setName(name);
        g.setImage(image);
        g.setPointsCost(pointsCost);
        g.setStock(stock);
        g.setDescription(description);
        g.setStatus(status);
        g.setGoodsType(goodsType);
        g.setCouponId(couponId);
        return g;
    }
}
