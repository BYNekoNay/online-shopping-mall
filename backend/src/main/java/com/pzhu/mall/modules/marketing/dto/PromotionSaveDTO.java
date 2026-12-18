package com.pzhu.mall.modules.marketing.dto;

import com.pzhu.mall.modules.marketing.entity.Promotion;

import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;
import java.time.LocalDateTime;

/**
 * 管理端促销活动保存入参（白名单 DTO）。
 *
 * <p>审计修复（P1-12）：原 {@code @RequestBody Promotion} 直接绑定实体，调用方可写入
 * {@code id} / {@code isDeleted} 等敏感字段（软删复活、覆盖他人促销）。改为白名单 DTO，
 * 并强制校验名称/类型/范围/时间窗/rule_json 必填非空。</p>
 */
public class PromotionSaveDTO {

    @NotBlank(message = "促销名称不能为空")
    @Size(max = 50, message = "促销名称最长50字符")
    private String name;

    /** 1=限时折扣 2=满减 3=满赠 4=组合套餐 */
    @NotNull(message = "促销类型不能为空")
    @Min(value = 1, message = "促销类型仅支持 1~4")
    @Max(value = 4, message = "促销类型仅支持 1~4")
    private Integer type;

    /** 活动规则 JSON，如 {"discountPercent":0.8} */
    @NotBlank(message = "活动规则 rule_json 不能为空")
    @Size(max = 1000, message = "活动规则最长1000字符")
    private String ruleJson;

    @NotBlank(message = "促销范围 scope 不能为空")
    private String scope;

    /** 范围 ID（SHOP 时为店铺 ID） */
    private Long scopeId;

    @NotNull(message = "活动开始时间不能为空")
    private LocalDateTime startTime;

    @NotNull(message = "活动结束时间不能为空")
    private LocalDateTime endTime;

    /** 1=进行中 0=已下线（缺省由服务层置 1） */
    @Min(value = 0, message = "状态仅支持 0/1")
    @Max(value = 1, message = "状态仅支持 0/1")
    private Integer status;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Integer getType() { return type; }
    public void setType(Integer type) { this.type = type; }
    public String getRuleJson() { return ruleJson; }
    public void setRuleJson(String ruleJson) { this.ruleJson = ruleJson; }
    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }
    public Long getScopeId() { return scopeId; }
    public void setScopeId(Long scopeId) { this.scopeId = scopeId; }
    public LocalDateTime getStartTime() { return startTime; }
    public void setStartTime(LocalDateTime startTime) { this.startTime = startTime; }
    public LocalDateTime getEndTime() { return endTime; }
    public void setEndTime(LocalDateTime endTime) { this.endTime = endTime; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }

    /**
     * 转实体：仅拷贝白名单字段，id / isDeleted / createTime 一律不接收。
     */
    public Promotion toEntity() {
        Promotion p = new Promotion();
        p.setName(name);
        p.setType(type);
        p.setRuleJson(ruleJson);
        p.setScope(scope);
        p.setScopeId(scopeId);
        p.setStartTime(startTime);
        p.setEndTime(endTime);
        p.setStatus(status);
        return p;
    }
}
