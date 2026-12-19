package com.pzhu.mall.modules.admin.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.admin.entity.Dict;
import com.pzhu.mall.modules.admin.entity.OperationLog;
import com.pzhu.mall.modules.admin.mapper.DictMapper;
import com.pzhu.mall.modules.admin.mapper.OperationLogMapper;
import com.pzhu.mall.modules.admin.service.OperationLogService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 管理员端系统管理控制器（操作日志 + 数据字典）。
 */
@Tag(name = "管理员-系统管理")
@RestController
@RequestMapping("/api/admin/system")
@RequireRole(3)
public class AdminSystemController {

    @Resource
    private OperationLogMapper operationLogMapper;

    @Resource
    private DictMapper dictMapper;

    @Resource
    private OperationLogService operationLogService;

    @Operation(summary = "操作日志列表")
    @GetMapping("/logs")
    public Result<PageResult<OperationLog>> logs(
            @RequestParam(defaultValue = "1") Integer pageNum,
            @RequestParam(defaultValue = "10") Integer pageSize,
            @RequestParam(required = false) Long operatorId,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime) {
        var qw = new LambdaQueryWrapper<OperationLog>()
                .orderByDesc(OperationLog::getCreateTime);

        if (operatorId != null) {
            qw.eq(OperationLog::getOperatorId, operatorId);
        }
        try {
            LocalDateTime s = null;
            LocalDateTime e = null;
            if (startTime != null && !startTime.trim().isEmpty()) {
                s = java.time.LocalDate.parse(startTime.trim()).atStartOfDay();
            }
            if (endTime != null && !endTime.trim().isEmpty()) {
                e = java.time.LocalDate.parse(endTime.trim()).atTime(23, 59, 59);
            }
            if (s != null && e != null && s.isAfter(e)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
            }
            if (s != null && e != null) {
                qw.between(OperationLog::getCreateTime, s, e);
            } else if (s != null) {
                qw.ge(OperationLog::getCreateTime, s);
            } else if (e != null) {
                qw.le(OperationLog::getCreateTime, e);
            }
        } catch (java.time.format.DateTimeParseException ex) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "日期格式错误，正确格式：yyyy-MM-dd");
        }

        // 第6批 P1-13：分页参数下界/上界保护（pageNum>=1，pageSize∈[1,100]）
        int safePageNum = com.pzhu.mall.common.util.SqlLikeUtils.safePageNum(pageNum);
        int safePageSize = com.pzhu.mall.common.util.SqlLikeUtils.safePageSize(pageSize, 10);
        Page<OperationLog> page = new Page<>(safePageNum, safePageSize);
        var result = operationLogMapper.selectPage(page, qw);
        return Result.success(PageResult.of(result));
    }

    @Operation(summary = "数据字典列表")
    @GetMapping("/dicts")
    public Result<List<Dict>> dicts() {
        return Result.success(dictMapper.selectList(null));
    }

    @Operation(summary = "创建字典项")
    @PostMapping("/dicts")
    public Result<Long> createDict(@RequestBody com.pzhu.mall.modules.admin.dto.DictSaveDTO dto) {
        validateDict(dto, true);
        Dict dict = dto.toEntity();
        try {
            dictMapper.insert(dict);
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典项已存在（dictType + dictKey 重复）");
        }
        Long operatorId = LoginUserContext.getCurrentUserId();
        operationLogService.record(operatorId, "创建字典项:" + dict.getDictKey(), "字典#" + dict.getId());
        return Result.success(dict.getId());
    }

    @Operation(summary = "更新字典项")
    @PutMapping("/dicts/{id}")
    public Result<Void> updateDict(@PathVariable Long id,
                                   @RequestBody com.pzhu.mall.modules.admin.dto.DictSaveDTO dto) {
        validateDict(dto, false);
        Dict dict = dto.toEntityForUpdate();
        dict.setId(id);
        int rows;
        try {
            rows = dictMapper.updateById(dict);
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典项已存在（dictType + dictKey 重复）");
        }
        if (rows <= 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "字典项不存在");
        }
        Long operatorId = LoginUserContext.getCurrentUserId();
        operationLogService.record(operatorId, "更新字典项:" + dict.getDictKey(), "字典#" + id);
        return Result.success();
    }

    /** 审计修复（P2/P1-13）：字典 DTO 字段必填与列宽校验，避免 NOT NULL 列收到空值抛 500。 */
    private void validateDict(com.pzhu.mall.modules.admin.dto.DictSaveDTO dto, boolean isCreate) {
        if (dto == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请求参数不能为空");
        }
        if ((isCreate || dto.getDictType() != null)
                && (dto.getDictType() == null || dto.getDictType().trim().isEmpty())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典类型不能为空");
        }
        if ((isCreate || dto.getDictKey() != null)
                && (dto.getDictKey() == null || dto.getDictKey().trim().isEmpty())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典键不能为空");
        }
        if ((isCreate || dto.getDictValue() != null)
                && (dto.getDictValue() == null || dto.getDictValue().trim().isEmpty())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典值不能为空");
        }
        if (dto.getDictType() != null && dto.getDictType().length() > 50) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典类型最长50字符");
        }
        if (dto.getDictKey() != null && dto.getDictKey().length() > 50) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典键最长50字符");
        }
        if (dto.getDictValue() != null && dto.getDictValue().length() > 100) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典值最长100字符");
        }
        if (dto.getStatus() != null && dto.getStatus() != 0 && dto.getStatus() != 1) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "字典状态仅支持 0/1");
        }
    }

    @Operation(summary = "删除字典项")
    @DeleteMapping("/dicts/{id}")
    public Result<Void> deleteDict(@PathVariable Long id) {
        int rows = dictMapper.deleteById(id);
        // 第8批 P2：未命中记录（不存在）不写操作日志，直接返回不存在
        if (rows <= 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "字典项不存在");
        }
        Long operatorId = LoginUserContext.getCurrentUserId();
        operationLogService.record(operatorId, "删除字典项", "字典#" + id);
        return Result.success();
    }
}
