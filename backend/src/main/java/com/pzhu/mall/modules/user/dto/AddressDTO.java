package com.pzhu.mall.modules.user.dto;

import com.pzhu.mall.modules.user.entity.Address;

import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Pattern;
import javax.validation.constraints.Size;

/**
 * 收货地址请求 DTO（审计修复 P1-11）。
 *
 * <p>原实现直接用 {@code Address} 实体接收请求体（Mass Assignment 风险：客户端可传
 * {@code id} / {@code userId} / {@code isDeleted} / {@code createTime} 等字段）。
 * 本 DTO 只开放业务允许的 7 个字段，服务端再转换为实体。</p>
 *
 * <p>长度与 {@code address} 表列宽对齐：receiver/province/city/district VARCHAR(50)，
 * detail VARCHAR(255)（此处收紧到 200）。</p>
 */
public class AddressDTO {

    @NotBlank(message = "收货人不能为空")
    @Size(max = 50, message = "收货人最长50字符")
    private String receiver;

    @NotBlank(message = "手机号不能为空")
    @Pattern(regexp = "^1[3-9]\\d{9}$", message = "手机号格式不正确")
    private String phone;

    @NotBlank(message = "省份不能为空")
    @Size(max = 50, message = "省份最长50字符")
    private String province;

    @NotBlank(message = "城市不能为空")
    @Size(max = 50, message = "城市最长50字符")
    private String city;

    /** address.district 为 NOT NULL：原实现允许为空，入库时依赖 DB 默认值（不存在）会报错 */
    @NotBlank(message = "区/县不能为空")
    @Size(max = 50, message = "区/县最长50字符")
    private String district;

    @NotBlank(message = "详细地址不能为空")
    @Size(max = 200, message = "详细地址最长200字符")
    private String detail;

    /** 仅允许 0/1（不传则沿用服务端的默认地址规则） */
    @Min(value = 0, message = "是否默认地址只能为 0 或 1")
    @Max(value = 1, message = "是否默认地址只能为 0 或 1")
    private Integer isDefault;

    public String getReceiver() { return receiver; }
    public void setReceiver(String receiver) { this.receiver = receiver; }
    public String getPhone() { return phone; }
    public void setPhone(String phone) { this.phone = phone; }
    public String getProvince() { return province; }
    public void setProvince(String province) { this.province = province; }
    public String getCity() { return city; }
    public void setCity(String city) { this.city = city; }
    public String getDistrict() { return district; }
    public void setDistrict(String district) { this.district = district; }
    public String getDetail() { return detail; }
    public void setDetail(String detail) { this.detail = detail; }
    public Integer getIsDefault() { return isDefault; }
    public void setIsDefault(Integer isDefault) { this.isDefault = isDefault; }

    /**
     * 转换为实体（仅拷贝白名单字段，id/userId/isDeleted/时间戳一律不接收）。
     */
    public Address toEntity() {
        Address address = new Address();
        address.setReceiver(receiver);
        address.setPhone(phone);
        address.setProvince(province);
        address.setCity(city);
        address.setDistrict(district);
        address.setDetail(detail);
        address.setIsDefault(isDefault);
        return address;
    }
}
