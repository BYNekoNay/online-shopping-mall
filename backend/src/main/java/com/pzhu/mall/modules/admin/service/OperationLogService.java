package com.pzhu.mall.modules.admin.service;

import com.pzhu.mall.modules.admin.entity.OperationLog;
import com.pzhu.mall.modules.admin.mapper.OperationLogMapper;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;

/**
 * 操作日志服务。
 */
@Service
public class OperationLogService {

    @Resource
    private OperationLogMapper operationLogMapper;

    /**
     * 记录操作日志（默认管理员角色）。
     */
    public void record(Long operatorId, String operation, String target) {
        record(operatorId, 3, operation, target);
    }

    /**
     * 审计修复（P1-9）：operation / target 均为 VARCHAR(100)，
     * 超长（如把审核原因拼进 target）会触发 Data too long，导致外层审核事务整体回滚。
     * 此处按 100 字符截断，保证日志写入永不拖垮业务事务。
     */
    private static final int MAX_FIELD_LENGTH = 100;

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= MAX_FIELD_LENGTH ? value : value.substring(0, MAX_FIELD_LENGTH);
    }

    /**
     * 记录操作日志（AD-06 修复：operatorRole 参数化，支持商家等非管理员操作方）。
     */
    public void record(Long operatorId, Integer operatorRole, String operation, String target) {
        OperationLog log = new OperationLog();
        log.setOperatorId(operatorId);
        log.setOperatorRole(operatorRole != null ? operatorRole : 3);
        log.setOperation(truncate(operation));
        log.setTarget(truncate(target));
        log.setCreateTime(LocalDateTime.now());
        operationLogMapper.insert(log);
    }
}
