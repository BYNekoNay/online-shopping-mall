package com.pzhu.mall.modules.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.pzhu.mall.modules.product.entity.Product;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ProductMapper extends BaseMapper<Product> {

    /**
     * H-4 修复：无 SKU 商品的库存扣减（原子操作：UPDATE ... SET stock = stock - ? WHERE id = ? AND stock >= ?）。
     * <p>原实现仅在 skuId != null 分支扣减 SKU 库存，单规格商品（直接使用 product.stock）
     * 在下单、支付全链路零库存控制，可被无限超卖。</p>
     */
    boolean deductStock(@Param("productId") Long productId, @Param("quantity") int quantity);

    /**
     * 库存归还（原子操作：UPDATE ... SET stock = stock + ? WHERE id = ?）。
     * 用于退款审核通过后的库存恢复（O-01 修复）。
     */
    int restoreStock(@Param("productId") Long productId, @Param("quantity") int quantity);

    /**
     * O-04 修复：商品总库存的原子扣减（GREATEST 防负），
     * 用于 SKU 商品支付时同步 product.stock，替代"select + set + updateById"非原子读改写。
     * 与 deductStock 的区别：不做 stock >= ? 条件判断（sku 已原子扣减，product.stock 为汇总冗余）。
     */
    int deductStockUnchecked(@Param("productId") Long productId, @Param("quantity") int quantity);

    /**
     * F-14 修复：存量订单支付的商品库存扣减（快照语义，不带 {@code is_deleted = 0} 条件，
     * 口径同 {@code SkuMapper.deductStockForOrder}）。
     */
    boolean deductStockForOrder(@Param("productId") Long productId, @Param("quantity") int quantity);

    /**
     * F-14 修复：存量订单退款的商品库存回补（快照语义，不带 {@code is_deleted = 0} 条件）。
     */
    int restoreStockForOrder(@Param("productId") Long productId, @Param("quantity") int quantity);

    /**
     * F-14 修复：SKU 商品支付时同步商品总库存的快照语义版本（不带 {@code is_deleted = 0}，
     * GREATEST 防负同 {@link #deductStockUnchecked}）。
     */
    int deductStockUncheckedForOrder(@Param("productId") Long productId, @Param("quantity") int quantity);

    /**
     * 审计修复（P0-3）：原子累加商品销量（支付成功后对非赠品行调用）。
     * <p>原实现全链路从未累加 {@code product.sales}，销量恒为 0，
     * 导致"按销量排序"与热销推荐失真。SQL 原子自增，避免读-改-写并发丢失。</p>
     *
     * @return 受影响行数
     */
    int incrementSales(@Param("productId") Long productId, @Param("quantity") int quantity);

    /**
     * Issue #8：原子扣减商品销量（退款审核通过时对非赠品退款行调用），GREATEST 防负。
     */
    int decrementSales(@Param("productId") Long productId, @Param("quantity") int quantity);

    /** #23：购物车查询含已逻辑删除商品，用于向用户展示失效行并提供删除入口。 */
    java.util.List<com.pzhu.mall.modules.product.entity.Product> selectBatchIdsIncludeDeleted(@Param("ids") java.util.Collection<Long> ids);
}
