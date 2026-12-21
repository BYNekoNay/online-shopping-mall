package com.pzhu.mall.modules.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.product.entity.Sku;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface SkuMapper extends BaseMapper<Sku> {

    /**
     * 库存扣减（原子操作：UPDATE ... SET stock = stock - ? WHERE id = ? AND stock >= ?）。
     * 利用数据库行级锁防止并发超卖，返回 true 表示扣减成功。
     */
    boolean deductStock(@Param("skuId") Long skuId, @Param("quantity") int quantity);

    /**
     * 库存归还（原子操作：UPDATE ... SET stock = stock + ? WHERE id = ?）。
     * 用于退款审核通过后的库存恢复（O-01 修复）。
     */
    int restoreStock(@Param("skuId") Long skuId, @Param("quantity") int quantity);

    /**
     * F-14 修复：存量订单支付的库存扣减（快照语义，不带 {@code is_deleted = 0} 条件）。
     * <p>订单下单时已按当时 SKU 快照预留库存，商家事后软删该 SKU 不应让存量订单
     * 永远支付失败；软删行仍在表中，扣减照常落账（stock &gt;= ? 防超卖条件保留）。</p>
     */
    boolean deductStockForOrder(@Param("skuId") Long skuId, @Param("quantity") int quantity);

    /**
     * F-14 修复：存量订单退款的库存回补（快照语义，不带 {@code is_deleted = 0} 条件）。
     * <p>与支付扣减口径一致：已软删 SKU 的退款回补必须落账，否则库存账面漂移。</p>
     */
    int restoreStockForOrder(@Param("skuId") Long skuId, @Param("quantity") int quantity);
}
