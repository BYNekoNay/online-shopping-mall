package com.pzhu.mall.modules.statistics.service;

import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.entity.OrderItem;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 商家统计数据统计服务。
 */
@Service
public class MerchantStatisticsService {

    private static final Logger log = LoggerFactory.getLogger(MerchantStatisticsService.class);

    /** 热销商品榜单条数 */
    private static final int TOP_PRODUCT_LIMIT = 10;

    @Resource
    private OrderMapper orderMapper;

    @Resource
    private OrderItemMapper orderItemMapper;

    // B-3 审核修正：好评率需查评价表，补注入（此前未注入）
    @Resource
    private com.pzhu.mall.modules.product.mapper.ReviewMapper reviewMapper;

    /**
     * 销售统计（按日/周/月聚合）。
     *
     * <p>审计修复（P1-15）：金额改按订单实付口径（{@code orders.pay_amount}）统计。
     * 原实现按订单明细 {@code price × quantity} 累加，忽略了促销/优惠券/积分抵扣，
     * 销售金额虚高且与平台 GMV 口径不一致。</p>
     *
     * @param shopId      商家ID
     * @param startDate   开始日期
     * @param endDate     结束日期
     * @param granularity day / week / month
     * @return { totalAmount, totalOrders, trend: [{date, amount, orders}] }
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getSalesStatistics(Long shopId, LocalDate startDate, LocalDate endDate, String granularity) {
        log.info("[商家统计] shopId={}, range={}~{} , granularity={}", shopId, startDate, endDate, granularity);

        LocalDateTime start = startDate.atStartOfDay();
        // 第8批 P2：统一半开区间 [start, endDate+1 00:00)，避免 23:59:59 丢毫秒
        LocalDateTime end = endDate.plusDays(1).atStartOfDay();

        // 第8批 P1：分组聚合下推 SQL，避免把区间订单全量拉入内存汇总
        List<Map<String, Object>> rows = orderMapper.selectSalesBucketsByShop(shopId, start, end, granularity);
        BigDecimal totalAmount = BigDecimal.ZERO;
        int totalOrders = 0;
        List<Map<String, Object>> trend = new ArrayList<>();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                // 第9批 P2：非 BigDecimal 金额用 String 构造，避免 longValue() 截断小数
                Object rawAmount = row.get("amount");
                BigDecimal amount;
                if (rawAmount instanceof BigDecimal bd) {
                    amount = bd;
                } else if (rawAmount == null) {
                    amount = BigDecimal.ZERO;
                } else {
                    try {
                        amount = new BigDecimal(String.valueOf(rawAmount));
                    } catch (NumberFormatException e) {
                        amount = BigDecimal.ZERO;
                    }
                }
                int orders = row.get("orders") == null ? 0 : ((Number) row.get("orders")).intValue();
                totalAmount = totalAmount.add(amount);
                totalOrders += orders;
                Map<String, Object> entry = new HashMap<>();
                entry.put("date", row.get("bucket") == null ? "" : String.valueOf(row.get("bucket")));
                entry.put("amount", amount);
                entry.put("orders", orders);
                trend.add(entry);
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("totalAmount", totalAmount);
        result.put("totalOrders", totalOrders);
        result.put("trend", trend);
        return result;
    }

    /**
     * 热销商品 TOP10（排除赠品行）。
     *
     * <p>审计修复（P1-15）：改为 DB 聚合（{@code JOIN orders + GROUP BY product_id
     * ORDER BY amount DESC LIMIT 10}），原实现把店铺全部订单与明细加载进内存再排序，
     * 订单量大的店铺会 OOM / 慢查询。</p>
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getTopProducts(Long shopId) {
        log.info("[商家统计] 热销TOP10 shopId={}", shopId);

        List<Map<String, Object>> rows = orderItemMapper.selectTopProductsByShop(shopId, TOP_PRODUCT_LIMIT);
        if (rows == null || rows.isEmpty()) {
            return java.util.Collections.emptyList();
        }

        // 第8批 P1：好评率下推 SQL 聚合，避免拉取 TOP10 商品的全部评价行
        List<Long> topProductIds = rows.stream()
                .map(r -> toLongObject(r.get("productId")))
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toList());
        Map<Long, double[]> reviewStat = new java.util.HashMap<>();
        if (!topProductIds.isEmpty()) {
            List<Map<String, Object>> statRows = reviewMapper.selectPositiveStatsByProductIds(topProductIds);
            if (statRows != null) {
                for (Map<String, Object> row : statRows) {
                    Long pid = toLongObject(row.get("productId"));
                    if (pid == null) continue;
                    long total = row.get("total") == null ? 0L : ((Number) row.get("total")).longValue();
                    long good = row.get("good") == null ? 0L : ((Number) row.get("good")).longValue();
                    reviewStat.put(pid, new double[]{total, good});
                }
            }
        }

        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long productId = toLongObject(row.get("productId"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("productId", productId);
            m.put("name", row.get("name") == null ? "" : String.valueOf(row.get("name")));
            Object sales = row.get("sales");
            m.put("sales", sales instanceof Number ? ((Number) sales).intValue() : 0);
            m.put("amount", row.get("amount"));
            // B-3：好评率（无评价返回 null，前端显示 "-"）
            double[] stat = productId == null ? null : reviewStat.get(productId);
            m.put("positiveRate", stat != null && stat[0] > 0
                    ? Math.round(stat[1] * 100.0 / stat[0]) + "%"
                    : null);
            result.add(m);
        }
        return result;
    }

    /** 安全转 Long（null / 非数字返回 null）。 */
    private static Long toLongObject(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String bucketKey(LocalDateTime time, String granularity) {
        LocalDate d = time.toLocalDate();
        return switch (granularity) {
            // M-12 修复：周粒度取所在 ISO 周的周一作为桶键（原实现与 day 相同，按周聚合失效）
            case "week" -> d.with(java.time.DayOfWeek.MONDAY).toString();
            case "month" -> d.getYear() + "-" + String.format("%02d", d.getMonthValue());
            default -> d.toString();
        };
    }
}
