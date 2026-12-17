package com.pzhu.mall.modules.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.order.entity.Order;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Mapper
public interface OrderMapper extends BaseMapper<Order> {

    /**
     * 查询指定时间之前未支付的订单列表（供定时取消任务使用）。
     * 利用 idx_status_create_time 复合索引避免全表扫描。
     * <p>H-9 修复：阈值由调用方计算一次后直接传入；原实现 Java 侧 minusMinutes
     * 与 SQL 侧 DATE_SUB 各减一次，导致实际超时时间被双重减半。</p>
     */
    List<Order> selectTimeoutUnpaidOrders(@Param("threshold") LocalDateTime threshold);

    /**
     * 统计平台累计实付金额（GMV）。
     */
    BigDecimal selectAllTotalPayAmount();

    /**
     * 按天聚合 GMV 与有效订单量（管理端"运营趋势"数据源）。
     *
     * <p>口径与 {@link #selectAllTotalPayAmount()} 完全一致：排除待付款(0)、已取消(5)、已退款(7)，
     * 只统计已支付订单（1待发货/2已发货/3已收货/4已完成/6退款中），保证看板内部自洽。
     * <p>仅返回有订单的日期，无订单的日期由 Service 层补 0，避免前端出现断点。
     *
     * @param since 统计起始时间（含），一般为 N 天前的 00:00:00
     * @return [{statDate: 'yyyy-MM-dd', gmv: BigDecimal, orderCount: Long}]
     */
    @Select("SELECT DATE_FORMAT(create_time, '%Y-%m-%d') AS statDate, " +
            "COALESCE(SUM(pay_amount), 0) AS gmv, COUNT(*) AS orderCount " +
            "FROM orders WHERE is_deleted = 0 AND pay_amount IS NOT NULL " +
            "AND status IN (1, 2, 3, 4, 6) AND create_time >= #{since} " +
            "GROUP BY DATE_FORMAT(create_time, '%Y-%m-%d') " +
            "ORDER BY statDate")
    List<Map<String, Object>> selectDailySalesTrend(@Param("since") LocalDateTime since);
}
