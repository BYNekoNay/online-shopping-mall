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
        LocalDateTime end = endDate.atTime(23, 59, 59);

        // ST-01 修复：仅统计已支付有效订单（1待发货/2已发货/3已收货/4已完成/6退款中），
        // 待付款(0)/已取消(5)/已退款(7)不产生有效销售，与平台 GMV 口径一致（此前全部计入导致虚高）
        var qw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order>()
                .eq(Order::getShopId, shopId)
                .eq(Order::getIsDeleted, 0)
                .in(Order::getStatus, 1, 2, 3, 4, 6)
                .ge(Order::getCreateTime, start)
                .le(Order::getCreateTime, end)
                .orderByAsc(Order::getCreateTime);
        List<Order> orders = orderMapper.selectList(qw);

        int totalOrders = orders.size();
        Map<String, BigDecimal> amountByBucket = new LinkedHashMap<>();
        Map<String, Integer> ordersByBucket = new LinkedHashMap<>();
        BigDecimal totalAmount = BigDecimal.ZERO;

        for (Order order : orders) {
            // 实付口径：优惠/积分抵扣后的实际成交金额
            BigDecimal realAmount = order.getPayAmount() != null ? order.getPayAmount() : BigDecimal.ZERO;
            totalAmount = totalAmount.add(realAmount);

            String bucket = bucketKey(order.getCreateTime(), granularity);
            amountByBucket.merge(bucket, realAmount, BigDecimal::add);
            ordersByBucket.merge(bucket, 1, Integer::sum);
        }

        List<Map<String, Object>> trend = new ArrayList<>();
        // WMI_WRONG_MAP_ITERATOR 修复：直接遍历 entrySet，避免 keySet 循环内重复 get
        for (Map.Entry<String, BigDecimal> bucketEntry : amountByBucket.entrySet()) {
            String bucket = bucketEntry.getKey();
            Map<String, Object> entry = new HashMap<>();
            entry.put("date", bucket);
            entry.put("amount", bucketEntry.getValue());
            entry.put("orders", ordersByBucket.getOrDefault(bucket, 0));
            trend.add(entry);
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

        // B-3：批量加载 TOP10 商品的评价，计算好评率（评分≥4 占比；无评价 → null）
        List<Long> topProductIds = rows.stream()
                .map(r -> toLongObject(r.get("productId")))
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toList());
        Map<Long, double[]> reviewStat = topProductIds.isEmpty()
                ? java.util.Collections.emptyMap()
                : reviewMapper.selectList(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<
                                com.pzhu.mall.modules.product.entity.Review>()
                                .in(com.pzhu.mall.modules.product.entity.Review::getProductId, topProductIds))
                .stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        com.pzhu.mall.modules.product.entity.Review::getProductId,
                        java.util.stream.Collectors.collectingAndThen(
                                java.util.stream.Collectors.toList(),
                                list -> {
                                    long total = list.size();
                                    long good = list.stream()
                                            .filter(r -> r.getRating() != null && r.getRating() >= 4)
                                            .count();
                                    return new double[]{total, good};
                                })));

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
