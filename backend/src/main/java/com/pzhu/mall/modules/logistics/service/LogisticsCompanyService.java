package com.pzhu.mall.modules.logistics.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.logistics.entity.LogisticsCompany;
import com.pzhu.mall.modules.logistics.mapper.LogisticsCompanyMapper;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.List;

/**
 * 物流公司字典服务（C-4 物流公司信息维护）。
 */
@Service
public class LogisticsCompanyService {

    @Resource
    private LogisticsCompanyMapper logisticsCompanyMapper;

    /** 启用列表（商家发货下拉，按 sort 排序）。 */
    public List<LogisticsCompany> listEnabled() {
        return logisticsCompanyMapper.selectList(
                new LambdaQueryWrapper<LogisticsCompany>()
                        .eq(LogisticsCompany::getStatus, 1)
                        .orderByAsc(LogisticsCompany::getSort)
                        .orderByAsc(LogisticsCompany::getId));
    }

    /** 管理端全量列表。 */
    public List<LogisticsCompany> adminList() {
        return logisticsCompanyMapper.selectList(
                new LambdaQueryWrapper<LogisticsCompany>()
                        .orderByAsc(LogisticsCompany::getSort)
                        .orderByAsc(LogisticsCompany::getId));
    }

    public void create(LogisticsCompany company) {
        // 第7批 P2-9：创建强制忽略客户端传入主键，避免指定 ID 覆盖/冲突
        company.setId(null);
        validate(company);
        if (company.getSort() == null) {
            company.setSort(0);
        }
        if (company.getStatus() == null) {
            company.setStatus(1);
        }
        logisticsCompanyMapper.insert(company);
    }

    public void update(LogisticsCompany company) {
        if (company.getId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "公司ID不能为空");
        }
        // 第9批 P1：更新前校验存在性，避免不存在 ID 静默返回成功
        LogisticsCompany existing = logisticsCompanyMapper.selectById(company.getId());
        if (existing == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "物流公司不存在");
        }
        validate(company);
        logisticsCompanyMapper.updateById(company);
    }

    public void delete(Long id) {
        logisticsCompanyMapper.deleteById(id);
    }

    private void validate(LogisticsCompany c) {
        if (c.getName() == null || c.getName().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "公司名称不能为空");
        }
        if (c.getName().length() > 50) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "公司名称最长50字符");
        }
        if (c.getCode() == null || c.getCode().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "公司编码不能为空");
        }
        if (c.getCode().length() > 20) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "公司编码最长20字符");
        }
        // 第7批 P2-9：状态仅允许 null（默认启用）/0 停用/1 启用
        if (c.getStatus() != null && c.getStatus() != 0 && c.getStatus() != 1) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "公司状态不合法");
        }
    }
}
