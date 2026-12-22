package com.pzhu.mall.modules.statistics.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.security.RequireRole;
import com.pzhu.mall.modules.statistics.service.PlatformStatisticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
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

    @Resource
    private org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    @Resource
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @Operation(summary = "GMV/用户增长/转化率/推荐效果总览")
    @RequireRole({3})
    @GetMapping
    public Result<Map<String, Object>> dashboard() {
        return Result.success(platformStatisticsService.getDashboard());
    }

    /**
     * #25 T-3：读取每日预计算写入 Redis 的平台看板快照及生成时间。
     * <p>看板以实时聚合为主，本接口用于展示/核对最近一次预计算快照，避免快照只写不读。</p>
     */
    @Operation(summary = "最近一次平台看板预计算快照")
    @RequireRole({3})
    @GetMapping("/snapshot")
    public Result<Map<String, Object>> dashboardSnapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            if (stringRedisTemplate == null || objectMapper == null) {
                result.put("available", false);
                return Result.success(result);
            }
            String json = stringRedisTemplate.opsForValue().get(
                    com.pzhu.mall.modules.statistics.task.StatisticsSnapshotTask.DASHBOARD_CACHE_KEY);
            if (json == null || json.isBlank()) {
                result.put("available", false);
                return Result.success(result);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> data = objectMapper.readValue(json, Map.class);
            result.put("available", true);
            result.put("data", data);
            String ts = stringRedisTemplate.opsForValue().get(
                    com.pzhu.mall.modules.statistics.task.StatisticsSnapshotTask.DASHBOARD_CACHE_TIME_KEY);
            if (ts != null && !ts.isBlank()) {
                try {
                    long millis = Long.parseLong(ts.trim());
                    result.put("computedAt", Instant.ofEpochMilli(millis)
                            .atZone(ZoneId.systemDefault())
                            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
                } catch (NumberFormatException ignored) {
                    // 时间戳格式异常时仍返回快照数据
                }
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            result.put("available", false);
        } catch (RuntimeException e) {
            result.put("available", false);
        }
        return Result.success(result);
    }

    @Operation(summary = "PV/UV/跳出率/停留时长/转化漏斗等细项统计")
    @RequireRole({3})
    @GetMapping("/statistics/detail")
    public Result<Map<String, Object>> statisticsDetail(
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate) {
        LocalDate today = LocalDate.now();
        LocalDate start;
        LocalDate end;
        try {
            // 第7批 P2-14：日期解析异常转 PARAM_ERROR，支持单边/空值参数
            start = (startDate != null && !startDate.trim().isEmpty())
                    ? LocalDate.parse(startDate.trim()) : today.minusDays(30);
            end = (endDate != null && !endDate.trim().isEmpty())
                    ? LocalDate.parse(endDate.trim()) : today;
        } catch (java.time.format.DateTimeParseException e) {
            throw new com.pzhu.mall.common.exception.BusinessException(
                    com.pzhu.mall.common.enums.ErrorCode.PARAM_ERROR, "日期格式错误，正确格式：yyyy-MM-dd");
        }
        if (start.isAfter(end)) {
            throw new com.pzhu.mall.common.exception.BusinessException(
                    com.pzhu.mall.common.enums.ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        if (java.time.temporal.ChronoUnit.DAYS.between(start, end) > 365) {
            throw new com.pzhu.mall.common.exception.BusinessException(
                    com.pzhu.mall.common.enums.ErrorCode.PARAM_ERROR, "统计区间不能超过365天");
        }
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

    @Resource
    private com.pzhu.mall.modules.order.mapper.PaymentMapper paymentMapper;

    @Operation(summary = "支付记录查询（#25 S-9：含退款状态 3/4）")
    @RequireRole({3})
    @GetMapping("/payments")
    public Result<List<com.pzhu.mall.modules.order.entity.Payment>> payments(
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) Long orderId) {
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.Payment> qw =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        if (status != null) qw.eq(com.pzhu.mall.modules.order.entity.Payment::getStatus, status);
        if (orderId != null) qw.eq(com.pzhu.mall.modules.order.entity.Payment::getOrderId, orderId);
        qw.orderByDesc(com.pzhu.mall.modules.order.entity.Payment::getCreateTime).last("LIMIT 200");
        return Result.success(paymentMapper.selectList(qw));
    }
}
