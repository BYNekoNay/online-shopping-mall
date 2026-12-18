package com.pzhu.mall.modules.shop.dto;

/**
 * 更新店铺信息 DTO。
 */
public class ShopUpdateDTO {

    @javax.validation.constraints.Size(max = 100, message = "店铺名称最长100字符")
    private String name;
    // 审计修复（P1-13）：shop.logo 为 VARCHAR(255)、description 为 VARCHAR(500)，与列宽对齐
    @javax.validation.constraints.Size(max = 255, message = "Logo URL最长255字符")
    private String logo;
    @javax.validation.constraints.Size(max = 500, message = "店铺描述最长500字符")
    private String description;
    @javax.validation.constraints.Size(max = 20000, message = "装修配置过长")
    private String decorationConfig;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getLogo() { return logo; }
    public void setLogo(String logo) { this.logo = logo; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getDecorationConfig() { return decorationConfig; }
    public void setDecorationConfig(String decorationConfig) { this.decorationConfig = decorationConfig; }
}
