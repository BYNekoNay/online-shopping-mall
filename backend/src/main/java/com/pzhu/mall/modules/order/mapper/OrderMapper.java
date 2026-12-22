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
     * 游标分页查询超时未支付订单（供定时取消任务使用）。
     *
     * <p>审计修复（P0-1）：原实现 {@code selectTimeoutUnpaidOrders} 固定 {@code LIMIT 100} 且无游标，
     * 任务循环用同一条 SQL 反复拉取"前 100 条"——当整批订单因 Redis 取消锁被跳过（其他实例处理中）
     * 或取消异常时，批次不推进且查询结果不变，形成死循环。改为 {@code id > lastId ORDER BY id ASC}
     * 主键游标分页，调用方每批推进 lastId，保证不漏行、不重复、无死循环。</p>
     *
     * @param threshold 超时阈值（create_time &lt;= threshold，由调用方计算一次）
     * @param lastId    上一批最大主键（首批传 0）
     * @param limit     每批条数
     */
    List<Order> selectTimeoutUnpaidOrdersAfterId(@Param("threshold") LocalDateTime threshold,
                                                 @Param("lastId") Long lastId,
                                                 @Param("limit") int limit);

    /**
     * 第6批 P1-5：商家对账查询（显式 SQL，不受 MP 全局逻辑删除 is_deleted=0 注入影响）。
     * 买家软删订单只影响买家侧展示，商家对账必须仍能看到订单流水。
     */
    List<Order> selectByShopIdIncludeDeleted(@Param("shopId") Long shopId, @Param("status") Integer status,
                                               @Param("offset") int offset, @Param("limit") int limit);

    /** 第9批 P1：商家订单分页总数（含买家软删订单）。 */
    long countByShopIdIncludeDeleted(@Param("shopId") Long shopId, @Param("status") Integer status);

    /** 第6批 P1-5：按 ID 查询订单（含买家已软删），供商家订单详情对账使用。 */
    Order selectByIdIncludeDeleted(@Param("id") Long id);

    /** 第6批 P1-5：店铺全部订单 ID（含买家已软删），供商家退款列表过滤。 */
    List<Long> selectOrderIdsByShopIdIncludeDeleted(@Param("shopId") Long shopId);

    /** 第6批 P1-5：用户全部订单 ID（含买家已软删），供用户退款列表过滤。 */
    List<Long> selectOrderIdsByUserIdIncludeDeleted(@Param("userId") Long userId);

    /**
     * 统计平台累计实付金额（GMV）。
     */
    BigDecimal selectAllTotalPayAmount();

    /**
     * 按天聚合 GMV 与有效订单量（管理端"运营趋势"数据源）。
     *
     * <p>口径与 {@link #selectAllTotalPayAmount()} 完全一致：排除待付款(0)、已取消(5)、已退款(7)，
     * 只统计已支付订单（1待发货/2已发货/4已完成/6退款中，确认收货直跳已完成，无状态3），保证看板内部自洽。
     * <p>仅返回有订单的日期，无订单的日期由 Service 层补 0，避免前端出现断点。
     *
     * @param since 统计起始时间（含），一般为 N 天前的 00:00:00
     * @return [{statDate: 'yyyy-MM-dd', gmv: BigDecimal, orderCount: Long}]
     */
    // #17：GMV 趋势冲减已通过退款金额，并排除整单全退(status=7)与软删订单
    @Select("SELECT DATE_FORMAT(o.create_time, '%Y-%m-%d') AS statDate, " +
            "COALESCE(SUM(o.pay_amount - COALESCE(r.refunded, 0)), 0) AS gmv, COUNT(*) AS orderCount " +
            "FROM orders o LEFT JOIN (SELECT order_id, SUM(amount) AS refunded FROM refund WHERE status = 1 GROUP BY order_id) r " +
            "ON r.order_id = o.id " +
            "WHERE o.is_deleted = 0 AND o.pay_amount IS NOT NULL " +
            "AND o.status IN (1, 2, 4, 6) AND o.create_time >= #{since} " +
            "GROUP BY DATE_FORMAT(o.create_time, '%Y-%m-%d') " +
            "ORDER BY statDate")
    List<Map<String, Object>> selectDailySalesTrend(@Param("since") LocalDateTime since);

    /** #18：查询已发货且物流创建时间早于阈值（待自动确认收货）的订单 ID（游标分页）。 */
    @Select("SELECT o.id FROM orders o LEFT JOIN logistics l ON l.order_id = o.id " +
            "WHERE o.status = 2 AND o.is_deleted = 0 " +
            "AND COALESCE(l.create_time, o.update_time) IS NOT NULL " +
            "AND COALESCE(l.create_time, o.update_time) <= #{threshold} " +
            "AND o.id > #{lastId} ORDER BY o.id ASC LIMIT #{limit}")
    List<Long> selectShippedForAutoConfirmAfterId(@Param("threshold") LocalDateTime threshold,
                                                  @Param("lastId") Long lastId,
                                                  @Param("limit") int limit);

    /** 第8批 P1：商家销售趋势下推 SQL 分组聚合（按日/周/月桶）。 */
    List<Map<String, Object>> selectSalesBucketsByShop(@Param("shopId") Long shopId,
                                                       @Param("start") LocalDateTime start,
                                                       @Param("end") LocalDateTime end,
                                                       @Param("granularity") String granularity);

    /** 第8批 P1：管理员用户详情总消费金额下推到 SQL SUM，避免拉取用户全部订单进内存。 */
    // #17：用户累计消费同样冲减已通过退款金额
    @Select("SELECT COALESCE(SUM(o.pay_amount - COALESCE(r.refunded, 0)), 0) FROM orders o " +
            "LEFT JOIN (SELECT order_id, SUM(amount) AS refunded FROM refund WHERE status = 1 GROUP BY order_id) r " +
            "ON r.order_id = o.id " +
            "WHERE o.user_id = #{userId} AND o.is_deleted = 0 AND o.status IN (1, 2, 4, 6)")
    BigDecimal sumPayAmountByUserId(@Param("userId") Long userId);
}
