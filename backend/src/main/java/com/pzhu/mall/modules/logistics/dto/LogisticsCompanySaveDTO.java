package com.pzhu.mall.modules.logistics.dto;

import com.pzhu.mall.modules.logistics.entity.LogisticsCompany;

import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Size;

/**
 * 第9批 P1：物流公司管理白名单入参，禁止绑定 id/createTime 等实体字段。
 */
public class LogisticsCompanySaveDTO {

    @NotBlank(message = "公司名称不能为空")
    @Size(max = 50, message = "公司名称最长50字符")
    private String name;

    @NotBlank(message = "公司编码不能为空")
    @Size(max = 20, message = "公司编码最长20字符")
    private String code;

    @Min(value = 0, message = "排序值不能为负数")
    private Integer sort;

    @Min(value = 0, message = "状态仅支持 0/1")
    @Max(value = 1, message = "状态仅支持 0/1")
    private Integer status;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public Integer getSort() { return sort; }
    public void setSort(Integer sort) { this.sort = sort; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }

    public LogisticsCompany toEntity() {
        LogisticsCompany company = new LogisticsCompany();
        company.setName(name);
        company.setCode(code);
        company.setSort(sort);
        company.setStatus(status);
        return company;
    }
}