package com.pzhu.mall.modules.statistics.controller;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import com.pzhu.mall.modules.shop.service.ShopService;
import com.pzhu.mall.modules.statistics.service.MerchantStatisticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * 商家端数据统计控制器。
 */
@Tag(name = "商家数据统计")
@RestController
@RequestMapping("/api/merchant/statistics")
public class MerchantStatisticsController {

    /** 审计修复（P1-15）：单次查询最大跨度（天），防止一次拉全表 */
    static final int MAX_RANGE_DAYS = 365;

    @Resource
    private MerchantStatisticsService merchantStatisticsService;

    @Resource
    private ShopService shopService;

    @Operation(summary = "销售统计")
    @RequireRole({2})
    @GetMapping("/sales")
    public Result<Map<String, Object>> sales(
            @RequestParam String startDate,
            @RequestParam String endDate,
            @RequestParam(defaultValue = "day") String granularity) {
        // 审计修复（P1-15）：日期校验前置——startDate<=endDate 且跨度<=365 天；
        // 原实现无任何校验，反向区间恒返回空、跨年区间会全量扫描订单表
        LocalDate start = parseDate(startDate, "startDate");
        LocalDate end = parseDate(endDate, "endDate");
        if (end.isBefore(start)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "结束日期不能早于开始日期");
        }
        long span = ChronoUnit.DAYS.between(start, end);
        if (span > MAX_RANGE_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "查询跨度不能超过 " + MAX_RANGE_DAYS + " 天");
        }
        Long userId = LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdForFulfillmentOrThrow(userId);
        Map<String, Object> data = merchantStatisticsService.getSalesStatistics(shopId, start, end, granularity);
        return Result.success(data);
    }

    @Operation(summary = "热销商品TOP10")
    @RequireRole({2})
    @GetMapping("/top-products")
    public Result<?> topProducts() {
        Long userId = LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdForFulfillmentOrThrow(userId);
        return Result.success(merchantStatisticsService.getTopProducts(shopId));
    }

    /**
     * 审计修复（P1-15）：日期解析失败转业务异常（原实现直接抛 DateTimeParseException → 500）。
     */
    private static LocalDate parseDate(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, field + " 不能为空，格式：yyyy-MM-dd");
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    field + " 格式错误，正确格式：yyyy-MM-dd");
        }
    }
}
