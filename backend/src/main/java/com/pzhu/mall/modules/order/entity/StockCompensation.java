package com.pzhu.mall.modules.order.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * Redis 库存归还补偿记录实体（对应 stock_compensation 表）。
 * <p>F-04 修复：取消/退款事务提交后归还 Redis 预扣库存失败时落一条补偿记录，
 * {@code StockReconcileTask} 定时重试归还，成功置 status=1，重试超限置 status=2。</p>
 */
@TableName("stock_compensation")
public class StockCompensation {

    /** 库存维度：SKU */
    public static final int DIMENSION_SKU = 1;

    /** 库存维度：商品（无 SKU） */
    public static final int DIMENSION_PRODUCT = 2;

    /** 状态：待重试 */
    public static final int STATUS_PENDING = 0;

    /** 状态：已完成 */
    public static final int STATUS_DONE = 1;

    /** 状态：已放弃（重试超限） */
    public static final int STATUS_ABANDONED = 2;

    @TableId(type = IdType.AUTO)
    private Long id;
    private Integer dimension;
    private Long targetId;
    private Integer quantity;
    private Integer retryCount;
    private Integer status;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Integer getDimension() { return dimension; }
    public void setDimension(Integer dimension) { this.dimension = dimension; }
    public Long getTargetId() { return targetId; }
    public void setTargetId(Long targetId) { this.targetId = targetId; }
    public Integer getQuantity() { return quantity; }
    public void setQuantity(Integer quantity) { this.quantity = quantity; }
    public Integer getRetryCount() { return retryCount; }
    public void setRetryCount(Integer retryCount) { this.retryCount = retryCount; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }
    public LocalDateTime getCreateTime() { return createTime; }
    public void setCreateTime(LocalDateTime createTime) { this.createTime = createTime; }
    public LocalDateTime getUpdateTime() { return updateTime; }
    public void setUpdateTime(LocalDateTime updateTime) { this.updateTime = updateTime; }
}
