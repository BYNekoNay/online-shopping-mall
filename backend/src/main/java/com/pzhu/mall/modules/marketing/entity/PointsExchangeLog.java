package com.pzhu.mall.modules.marketing.entity;

import java.time.LocalDateTime;

/**
 * 积分兑换记录实体（对应 points_exchange_log 表，C-1）。
 */
public class PointsExchangeLog {

    private Long id;
    private Long userId;
    private Long goodsId;
    private Integer pointsCost;
    // L-07 修复：兑换数量（此前只存总积分，商品积分价变更后数量不可追溯）
    private Integer quantity;
    // F-13 修复：客户端幂等请求 ID，与 (user_id, request_id) 唯一键配合防重复兑换
    private String requestId;
    private String goodsName;
    private LocalDateTime createTime;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Long getGoodsId() { return goodsId; }
    public void setGoodsId(Long goodsId) { this.goodsId = goodsId; }
    public Integer getPointsCost() { return pointsCost; }
    public void setPointsCost(Integer pointsCost) { this.pointsCost = pointsCost; }
    public Integer getQuantity() { return quantity; }
    public void setQuantity(Integer quantity) { this.quantity = quantity; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public String getGoodsName() { return goodsName; }
    public void setGoodsName(String goodsName) { this.goodsName = goodsName; }
    public LocalDateTime getCreateTime() { return createTime; }
    public void setCreateTime(LocalDateTime createTime) { this.createTime = createTime; }
}
