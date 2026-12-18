package com.pzhu.mall.modules.marketing.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import com.pzhu.mall.modules.marketing.entity.PointsRecord;
import com.pzhu.mall.modules.marketing.service.PointsService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.Map;

/**
 * 积分控制器。
 */
@Tag(name = "积分")
@RestController
@RequestMapping("/api/user/points")
@RequireRole(1)
public class PointsController {

    @Resource
    private UserMapper userMapper;

    @Resource
    private PointsService pointsService;

    @Operation(summary = "我的积分余额")
    @GetMapping
    public Result<Map<String, Object>> balance() {
        Long userId = LoginUserContext.getCurrentUserId();
        User user = userMapper.selectById(userId);
        int points = user != null && user.getPoints() != null ? user.getPoints() : 0;
        return Result.success(Map.of("points", points));
    }

    @Operation(summary = "积分变动流水")
    @GetMapping("/records")
    public Result<Map<String, Object>> records(
            @RequestParam(defaultValue = "1") Integer pageNum,
            @RequestParam(defaultValue = "20") Integer pageSize) {
        Long userId = LoginUserContext.getCurrentUserId();
        // 审计修复（P1-13）：分页参数钳制（pageNum>=1，pageSize∈[1,100]），响应回显钳制后的值
        int safePageNum = Math.max(1, pageNum == null ? 1 : pageNum);
        int safePageSize = Math.min(100, Math.max(1, pageSize == null ? 20 : pageSize));
        Page<PointsRecord> page = pointsService.listRecords(userId, safePageNum, safePageSize);
        return Result.success(Map.of(
                "records", page.getRecords(),
                "total", page.getTotal(),
                "pageNum", safePageNum,
                "pageSize", safePageSize
        ));
    }
}
