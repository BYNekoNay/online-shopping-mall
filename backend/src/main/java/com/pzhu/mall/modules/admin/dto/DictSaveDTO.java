package com.pzhu.mall.modules.admin.dto;

import com.pzhu.mall.modules.admin.entity.Dict;

/**
 * 数据字典保存入参（白名单 DTO，第6批 P1-13）。
 *
 * <p>原实现直接用 {@code @RequestBody Dict} 绑定实体，调用方可写入 id/createTime/updateTime
 * 等非业务字段。改为白名单 DTO 后仅允许 dictType / dictKey / dictValue / sort / status。</p>
 */
public class DictSaveDTO {

    private String dictType;
    private String dictKey;
    private String dictValue;
    private Integer sort;
    // 第8批 P2：状态仅允许 0/1
    @javax.validation.constraints.Min(value = 0, message = "状态仅支持 0/1")
    @javax.validation.constraints.Max(value = 1, message = "状态仅支持 0/1")
    private Integer status;

    public String getDictType() { return dictType; }
    public void setDictType(String dictType) { this.dictType = dictType; }
    public String getDictKey() { return dictKey; }
    public void setDictKey(String dictKey) { this.dictKey = dictKey; }
    public String getDictValue() { return dictValue; }
    public void setDictValue(String dictValue) { this.dictValue = dictValue; }
    public Integer getSort() { return sort; }
    public void setSort(Integer sort) { this.sort = sort; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }

    /** 转实体（创建场景：全字段）。 */
    public Dict toEntity() {
        Dict dict = new Dict();
        dict.setDictType(dictType == null ? null : dictType.trim());
        dict.setDictKey(dictKey == null ? null : dictKey.trim());
        dict.setDictValue(dictValue == null ? null : dictValue.trim());
        dict.setSort(sort);
        dict.setStatus(status == null ? Integer.valueOf(1) : status);
        return dict;
    }

    /** 转实体（更新场景：仅拷贝非 null 字段，保持部分更新语义）。 */
    public Dict toEntityForUpdate() {
        Dict dict = new Dict();
        if (dictType != null) {
            dict.setDictType(dictType.trim());
        }
        if (dictKey != null) {
            dict.setDictKey(dictKey.trim());
        }
        if (dictValue != null) {
            dict.setDictValue(dictValue.trim());
        }
        if (sort != null) {
            dict.setSort(sort);
        }
        if (status != null) {
            dict.setStatus(status);
        }
        return dict;
    }
}