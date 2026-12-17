package com.pzhu.mall.modules.behavior.dto;

/**
 * 页面离开回填 DTO。
 */
public class PageLeaveDTO {

    @javax.validation.constraints.NotNull(message = "停留时长不能为空")
    @javax.validation.constraints.Min(value = 0, message = "停留时长不能为负")
    @javax.validation.constraints.Max(value = 86400, message = "停留时长不能超过24小时")
    private Integer stayDuration;

    public Integer getStayDuration() { return stayDuration; }
    public void setStayDuration(Integer stayDuration) { this.stayDuration = stayDuration; }
}
