package com.pzhu.mall.modules.marketing.dto;

import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotNull;

/**
 * #19：积分商品库存显式增减入参（独立于资料编辑，避免旧表单快照覆盖并发兑换结果）。
 */
public class PointsStockAdjustDTO {

    @NotNull(message = "库存调整值不能为空")
    @Min(value = -1000000, message = "库存调整值过小")
    @Max(value = 1000000, message = "库存调整值过大")
    private Integer delta;

    public Integer getDelta() { return delta; }
    public void setDelta(Integer delta) { this.delta = delta; }
}