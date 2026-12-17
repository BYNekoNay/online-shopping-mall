package com.pzhu.mall.modules.statistics.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.security.RequireRole;
import com.pzhu.mall.modules.statistics.service.PlatformStatisticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 管理员端数据统计控制器。
 */
@Tag(name = "管理员数据统计")
@RestController
@RequestMapping("/api/admin/dashboard")
public class AdminDashboardController {

    @Resource
    private PlatformStatisticsService platformStatisticsService;

    @Operation(summary = "GMV/用户增长/转化率/推荐效果总览")
    @RequireRole({3})
    @GetMapping
    public Result<Map<String, Object>> dashboard() {
        return Result.success(platformStatisticsService.getDashboard());
    }

    @Operation(summary = "PV/UV/跳出率/停留时长/转化漏斗等细项统计")
    @RequireRole({3})
    @GetMapping("/statistics/detail")
    public Result<Map<String, Object>> statisticsDetail(
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate) {
        LocalDate start = startDate != null ? LocalDate.parse(startDate) : LocalDate.now().minusDays(30);
        LocalDate end = endDate != null ? LocalDate.parse(endDate) : LocalDate.now();
        return Result.success(platformStatisticsService.getStatisticsDetail(start, end));
    }

    /**
     * 近 N 天平台 GMV & 订单量趋势（独立子接口，不影响既有看板字段）。
     *
     * @param days 统计天数，默认 30，上限 90
     */
    @Operation(summary = "近 N 天平台 GMV 与订单量趋势（按天聚合，空日期补 0）")
    @RequireRole({3})
    @GetMapping("/sales-trend")
    public Result<List<Map<String, Object>>> salesTrend(@RequestParam(required = false) Integer days) {
        return Result.success(platformStatisticsService.getSalesTrend(days));
    }

    /**
     * 推荐效果与引擎状态监控（独立子接口，不影响既有看板字段）。
     *
     * <p>返回引擎概览、各推荐位 CTR、近 14 天曝光/点击趋势、算法来源分布。
     */
    @Operation(summary = "推荐引擎状态与推荐效果监控（CTR/趋势/策略分布）")
    @RequireRole({3})
    @GetMapping("/recommend-stats")
    public Result<Map<String, Object>> recommendStats() {
        return Result.success(platformStatisticsService.getRecommendStats());
    }
}
