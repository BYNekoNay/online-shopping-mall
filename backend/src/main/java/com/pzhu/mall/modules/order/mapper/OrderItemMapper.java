package com.pzhu.mall.modules.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.order.entity.OrderItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface OrderItemMapper extends BaseMapper<OrderItem> {

    /**
     * 商家热销商品 TOP N（DB 聚合）。
     *
     * <p>审计修复（P1-15）：原实现把店铺全部订单 + 全部明细加载进内存再排序取 TOP10，
     * 订单量大的店铺会 OOM / 慢查询。改为 JOIN + GROUP BY 聚合，排序与截断全部下推到 DB。</p>
     *
     * <p>口径：仅统计有效已支付订单（status IN (1,2,4,6)，排除待付款/已取消/已退款），
     * 排除赠品行（is_gift=1）。</p>
     *
     * @param shopId 店铺 ID
     * @param limit  返回条数（TOP N）
     * @return [{productId, name, sales, amount}]，按 amount 降序
     */
    @Select("SELECT oi.product_id AS productId, " +
            "MAX(oi.product_name_snapshot) AS name, " +
            "SUM(GREATEST(oi.quantity - COALESCE((SELECT SUM(CASE WHEN r.quantity IS NOT NULL AND r.quantity > 0 " +
            "THEN r.quantity ELSE oi.quantity END) FROM refund r WHERE r.order_id = o.id " +
            "AND r.order_item_id = oi.id AND r.status = 1), 0), 0)) AS sales, " +
            "SUM(oi.price * GREATEST(oi.quantity - COALESCE((SELECT SUM(CASE WHEN r.quantity IS NOT NULL AND r.quantity > 0 " +
            "THEN r.quantity ELSE oi.quantity END) FROM refund r WHERE r.order_id = o.id " +
            "AND r.order_item_id = oi.id AND r.status = 1), 0), 0)) AS amount " +
            "FROM order_item oi JOIN orders o ON o.id = oi.order_id " +
            "WHERE o.shop_id = #{shopId} AND o.is_deleted = 0 " +
            "AND o.status IN (1, 2, 4, 6) " +
            "AND (oi.is_gift IS NULL OR oi.is_gift = 0) " +
            // #17：按数量扣减已通过的行级退款（整单退款 status=7 已在上方排除），不再整行剔除
            "GROUP BY oi.product_id " +
            "HAVING SUM(GREATEST(oi.quantity - COALESCE((SELECT SUM(CASE WHEN r.quantity IS NOT NULL AND r.quantity > 0 " +
            "THEN r.quantity ELSE oi.quantity END) FROM refund r WHERE r.order_id = o.id " +
            "AND r.order_item_id = oi.id AND r.status = 1), 0), 0)) > 0 " +
            "ORDER BY amount DESC " +
            "LIMIT #{limit}")
    List<Map<String, Object>> selectTopProductsByShop(@Param("shopId") Long shopId, @Param("limit") int limit);

    /**
     * F-01 修复：统计某 SKU 在未支付订单（status=0）中的预留总量。
     * <p>Redis 可售库存的语义是"DB 账面库存 − 未支付订单预留"（DB 库存支付时才实扣），
     * StockService 懒加载与库存对账都以此重算可售量。赠品行同样预扣过库存，一并计入。</p>
     *
     * @return 预留总量（无预留时为 0）
     */
    @Select("SELECT COALESCE(SUM(oi.quantity), 0) FROM order_item oi " +
            "JOIN orders o ON o.id = oi.order_id " +
            "WHERE oi.sku_id = #{skuId} AND o.status = 0 AND o.is_deleted = 0")
    int sumUnpaidReservedBySku(@Param("skuId") Long skuId);

    /**
     * F-01 修复：统计某无 SKU 商品在未支付订单（status=0）中的预留总量（口径同上）。
     *
     * @return 预留总量（无预留时为 0）
     */
    @Select("SELECT COALESCE(SUM(oi.quantity), 0) FROM order_item oi " +
            "JOIN orders o ON o.id = oi.order_id " +
            "WHERE oi.product_id = #{productId} AND oi.sku_id IS NULL " +
            "AND o.status = 0 AND o.is_deleted = 0")
    int sumUnpaidReservedByProduct(@Param("productId") Long productId);
}
