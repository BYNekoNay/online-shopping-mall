package com.pzhu.mall.modules.cart.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.cart.entity.Cart;
import com.pzhu.mall.modules.cart.mapper.CartMapper;
import com.pzhu.mall.modules.cart.vo.CartVO;
import com.pzhu.mall.modules.product.entity.Category;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.mapper.CategoryMapper;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import com.pzhu.mall.security.LoginUserContext;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * 6.2 CartService 单元测试。
 * <p>覆盖加购校验（M-02：状态/SKU/库存/数量上限）、原子 upsert（M-05：累加优先 +
 * 唯一键冲突回退）、更新字段白名单（M-03 防 Mass Assignment）、归属校验。</p>
 */
class CartServiceTest {

    private CartMapper cartMapper;
    private ProductMapper productMapper;
    private SkuMapper skuMapper;
    private CartService service;

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Cart.class);
    }

    @BeforeEach
    void setUp() {
        cartMapper = mock(CartMapper.class);
        productMapper = mock(ProductMapper.class);
        skuMapper = mock(SkuMapper.class);
        service = new CartService();
        inject(service, "cartMapper", cartMapper);
        inject(service, "productMapper", productMapper);
        inject(service, "skuMapper", skuMapper);
        LoginUserContext.set(100L, 1);
    }

    @AfterEach
    void tearDown() {
        LoginUserContext.clear();
    }

    // ==================== add ====================

    @Test
    void add_newItem_insertsWithSelectedAndServerUserId() {
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(cartMapper.update(isNull(), any())).thenReturn(0);
        when(cartMapper.insert(any(Cart.class))).thenReturn(1);

        Cart req = new Cart();
        req.setId(999L);          // 请求体携带主键，必须被清空
        req.setUserId(888L);      // 请求体携带 userId，必须被覆盖为登录用户
        req.setProductId(10L);
        req.setQuantity(2);

        service.add(req);

        ArgumentCaptor<Cart> captor = ArgumentCaptor.forClass(Cart.class);
        verify(cartMapper).insert(captor.capture());
        Cart saved = captor.getValue();
        assertNull(saved.getId());
        assertEquals(100L, saved.getUserId());
        assertEquals(1, saved.getSelected());
        assertNotNull(saved.getCreateTime());
    }

    @Test
    void add_existingRow_atomicallyIncrements() {
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(cartMapper.selectList(any())).thenReturn(Collections.singletonList(cartRow(1L, 10L, null, 3)));
        when(cartMapper.update(isNull(), any())).thenReturn(1);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(2);
        service.add(req);

        verify(cartMapper).update(isNull(), any());
        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void add_existingRow_incrementsByRowIdNotByUserProductSku() {
        // F-03：累加必须按行 id 更新。原实现按 user+product+sku 条件更新，
        // 历史重复行存在时会同时累加多行，合计突破 99/库存上限
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(cartMapper.selectList(any())).thenReturn(Collections.singletonList(cartRow(1L, 10L, null, 3)));
        when(cartMapper.update(isNull(), any())).thenReturn(1);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(2);
        service.add(req);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Cart>>
                captor = org.mockito.ArgumentCaptor.forClass(
                        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(cartMapper).update(isNull(), captor.capture());
        var wrapper = captor.getValue();
        // MP 的条件参数在 getSqlSegment() 时才生成，先取 SQL 段再查参数表
        String segment = wrapper.getSqlSegment();
        assertTrue(wrapper.getParamNameValuePairs().containsValue(1L),
                "累加应按购物车行 id=1 更新: " + wrapper.getParamNameValuePairs());
        assertFalse(segment.contains("user_id"),
                "累加条件不得再按 user_id 匹配（会同时累加重复行）: " + segment);
    }

    @Test
    void add_duplicateRows_mergesIntoFirstRowAndDeletesExtras() {
        // F-03：历史重复行（V7 迁移前 sku_id=NULL 并发插入产生）加购时合并：
        // 保留最小 id 行、数量置为总量+本次，其余行删除，下单时不再数量翻倍
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(cartMapper.selectList(any()))
                .thenReturn(java.util.List.of(cartRow(1L, 10L, null, 3), cartRow(2L, 10L, null, 4)));

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(2);
        service.add(req);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Cart>>
                captor = org.mockito.ArgumentCaptor.forClass(
                        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(cartMapper).update(isNull(), captor.capture());
        // MP 的条件参数在 getSqlSegment() 时才生成，先取 SQL 段再查参数表
        captor.getValue().getSqlSegment();
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(9),
                "合并后数量应为 3+4+2=9: " + captor.getValue().getParamNameValuePairs());
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(1L),
                "合并应保留最小 id 行: " + captor.getValue().getParamNameValuePairs());
        verify(cartMapper).deleteById(2L);
        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void add_duplicateRows_totalOverStock_throws() {
        // 重复行按总量校验库存：3+48+2 > 库存 50 → 库存不足（原实现只看第一行会放行）
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(cartMapper.selectList(any()))
                .thenReturn(java.util.List.of(cartRow(1L, 10L, null, 3), cartRow(2L, 10L, null, 48)));

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(2);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
        verify(cartMapper, never()).deleteById(anyLong());
    }

    @Test
    void add_duplicateKeyConflict_fallsBackToIncrement() {
        // M-05 修复验证：并发加购时 INSERT 撞唯一键 → 回退为原子累加
        // F-03：回退时重新查询并发插入的行并按行 id 累加（sku_id_key 生成列使无 SKU 商品同样撞键）
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(cartMapper.selectList(any()))
                .thenReturn(Collections.emptyList(), Collections.singletonList(cartRow(7L, 10L, null, 1)));
        when(cartMapper.update(isNull(), any())).thenReturn(1);
        when(cartMapper.insert(any(Cart.class))).thenThrow(new DuplicateKeyException("uk_user_product_sku_key"));

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(2);

        assertDoesNotThrow(() -> service.add(req));
        verify(cartMapper).update(isNull(), any());
    }

    @Test
    void add_duplicateKeyConflict_incrementOverLimit_throws() {
        // 第 3 批 P1-7：唯一键冲突后的回退累加若仍超限（UPDATE 影响 0 行），
        // 必须显式报错，不得静默吞掉（否则用户看到"加购成功"但数量没变）
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(cartMapper.selectList(any()))
                .thenReturn(Collections.emptyList(), Collections.singletonList(cartRow(7L, 10L, null, 49)));
        when(cartMapper.update(isNull(), any())).thenReturn(0);
        when(cartMapper.insert(any(Cart.class))).thenThrow(new DuplicateKeyException("uk_user_product_sku_key"));

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(2);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        // stock=50 < 99，冲突回退累加失败应按库存不足返回（第10批 P0）
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
    }

    @Test
    void add_duplicateKeyConflict_incrementOverCartLimit_throwsParamError() {
        // 第10批 P0：库存充足但并发累加超过购物车上限 99 时返回 PARAM_ERROR
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 500));
        when(cartMapper.selectList(any()))
                .thenReturn(Collections.emptyList(), Collections.singletonList(cartRow(7L, 10L, null, 98)));
        when(cartMapper.update(isNull(), any())).thenReturn(0);
        when(cartMapper.insert(any(Cart.class))).thenThrow(new DuplicateKeyException("uk_user_product_sku_key"));

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(2);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void add_existingRow_overMaxQuantity_throws() {
        // P1-7：合并已有行时累加后超过 99 → 明确报错（不再跌入 insert 产生重复行）
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 500));
        when(cartMapper.selectList(any())).thenReturn(Collections.singletonList(cartRow(1L, 10L, null, 98)));

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(5);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(cartMapper, never()).update(isNull(), any());
        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void add_existingRow_overStock_throws() {
        // P1-7：合并已有行时累加后超过可售库存 → 库存不足
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(cartMapper.selectList(any())).thenReturn(Collections.singletonList(cartRow(1L, 10L, null, 45)));

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(10);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
        verify(cartMapper, never()).update(isNull(), any());
        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void add_multiSpecProduct_missingSkuId_throws() {
        // P1-7：多规格商品未选择规格 → 明确提示，不得按商品库存直接加购
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(skuMapper.selectCount(any())).thenReturn(2L);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(1);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("请先选择商品规格"));
        verify(cartMapper, never()).insert(any(Cart.class));
        verify(cartMapper, never()).update(isNull(), any());
    }

    @Test
    void add_singleSpecProduct_missingSkuId_passes() {
        // P1-7：单规格商品（无 SKU）仍可正常加购
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(skuMapper.selectCount(any())).thenReturn(0L);
        when(cartMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(cartMapper.insert(any(Cart.class))).thenReturn(1);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(1);

        assertDoesNotThrow(() -> service.add(req));
        verify(cartMapper).insert(any(Cart.class));
    }

    @Test
    void add_skuPresent_usesSkuStock() {
        Product product = onlineProduct(10L, 50);
        when(productMapper.selectById(10L)).thenReturn(product);
        Sku sku = new Sku();
        sku.setId(5L);
        sku.setProductId(10L); // C-1 后绑定校验要求 SKU 归属一致
        sku.setStock(3);
        when(skuMapper.selectById(5L)).thenReturn(sku);
        when(cartMapper.update(isNull(), any())).thenReturn(1);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setSkuId(5L);
        req.setQuantity(4); // 超过 SKU 库存 3（即使商品库存 50 足够）

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
    }

    @Test
    void add_quantityZero_throws() {
        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void add_productOffline_throws() {
        Product product = onlineProduct(10L, 50);
        product.setStatus(0); // 下架
        when(productMapper.selectById(10L)).thenReturn(product);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(1);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.PRODUCT_OFFLINE_ORDER.getCode(), ex.getCode());
    }

    @Test
    void add_productDeleted_throws() {
        Product product = onlineProduct(10L, 50);
        product.setIsDeleted(1);
        when(productMapper.selectById(10L)).thenReturn(product);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(1);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.PRODUCT_NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void add_skuNotFound_throws() {
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        when(skuMapper.selectById(5L)).thenReturn(null);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setSkuId(5L);
        req.setQuantity(1);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.SKU_NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    void add_skuBelongsToOtherProduct_throwsMismatch() {
        // C-1 修复验证：攻击载荷"商品10 + 商品777的低价SKU"必须被拒绝，且不写库
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        Sku foreignSku = new Sku();
        foreignSku.setId(5L);
        foreignSku.setProductId(777L); // 归属其他商品
        foreignSku.setStock(100);
        foreignSku.setPrice(new BigDecimal("0.01"));
        when(skuMapper.selectById(5L)).thenReturn(foreignSku);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setSkuId(5L);
        req.setQuantity(1);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.SKU_PRODUCT_MISMATCH.getCode(), ex.getCode());
        verify(cartMapper, never()).insert(any(Cart.class));
        verify(cartMapper, never()).update(isNull(), any());
    }

    @Test
    void add_skuMatchingProduct_passes() {
        // C-1 修复验证：归属一致的 SKU 正常加购（校验不误伤）
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 50));
        Sku sku = new Sku();
        sku.setId(5L);
        sku.setProductId(10L);
        sku.setStock(10);
        when(skuMapper.selectById(5L)).thenReturn(sku);
        when(cartMapper.selectList(any())).thenReturn(Collections.singletonList(cartRow(1L, 10L, 5L, 1)));
        when(cartMapper.update(isNull(), any())).thenReturn(1);

        Cart req = new Cart();
        req.setProductId(10L);
        req.setSkuId(5L);
        req.setQuantity(2);

        assertDoesNotThrow(() -> service.add(req));
        verify(cartMapper).update(isNull(), any());
    }

    @Test
    void add_exceedsMaxQuantity_throws() {
        // M-02 修复验证：单条购物车项上限 99
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 500));

        Cart req = new Cart();
        req.setProductId(10L);
        req.setQuantity(100);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.add(req));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    // ==================== update ====================

    @Test
    void update_onlyWritesWhitelistedFields() {
        // M-03 修复验证：updateById 的实体只含 id/quantity/selected，
        // userId/productId/skuId 一律为 null（MP 忽略 null 字段）
        // CR-02 修复：update 会校验商品 ONLINE 与库存，需 mock 商品查询
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setProductId(10L);
        when(cartMapper.selectById(1L)).thenReturn(exist);
        when(productMapper.selectById(10L)).thenReturn(onlineProduct(10L, 100));

        Cart data = new Cart();
        data.setQuantity(5);
        data.setSelected(0);
        data.setUserId(888L);      // 攻击载荷：必须被忽略
        data.setProductId(777L);   // 攻击载荷：必须被忽略

        service.update(1L, data);

        ArgumentCaptor<Cart> captor = ArgumentCaptor.forClass(Cart.class);
        verify(cartMapper).updateById(captor.capture());
        Cart written = captor.getValue();
        assertEquals(1L, written.getId());
        assertEquals(5, written.getQuantity());
        assertEquals(0, written.getSelected());
        assertNull(written.getUserId());
        assertNull(written.getProductId());
        assertNull(written.getSkuId());
    }

    @Test
    void update_notOwner_throws() {
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(999L);
        when(cartMapper.selectById(1L)).thenReturn(exist);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.update(1L, new Cart()));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
        verify(cartMapper, never()).updateById(any(Cart.class));
    }

    @Test
    void update_quantityZero_throws() {
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(100L);
        when(cartMapper.selectById(1L)).thenReturn(exist);

        Cart data = new Cart();
        data.setQuantity(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.update(1L, data));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    void update_productDeleted_throws() {
        // P1-6：商品已软删/不存在时禁止修改购物车行（原实现 product==null 时跳过校验）
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setProductId(10L);
        when(cartMapper.selectById(1L)).thenReturn(exist);
        when(productMapper.selectById(10L)).thenReturn(null);

        Cart data = new Cart();
        data.setQuantity(2);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.update(1L, data));
        assertEquals(ErrorCode.PRODUCT_NOT_FOUND.getCode(), ex.getCode());
        verify(cartMapper, never()).updateById(any(Cart.class));
    }

    @Test
    void update_productSoftDeleted_throws() {
        // P1-6：商品已软删（is_deleted=1）同样禁止修改
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setProductId(10L);
        when(cartMapper.selectById(1L)).thenReturn(exist);
        Product deleted = onlineProduct(10L, 100);
        deleted.setIsDeleted(1);
        when(productMapper.selectById(10L)).thenReturn(deleted);

        Cart data = new Cart();
        data.setQuantity(2);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.update(1L, data));
        assertEquals(ErrorCode.PRODUCT_NOT_FOUND.getCode(), ex.getCode());
        verify(cartMapper, never()).updateById(any(Cart.class));
    }

    @Test
    void update_productOffline_throws() {
        // P1-6：下架商品禁止修改购物车数量
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setProductId(10L);
        when(cartMapper.selectById(1L)).thenReturn(exist);
        Product offline = onlineProduct(10L, 100);
        offline.setStatus(0);
        when(productMapper.selectById(10L)).thenReturn(offline);

        Cart data = new Cart();
        data.setQuantity(2);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.update(1L, data));
        assertEquals(ErrorCode.PRODUCT_OFFLINE_ORDER.getCode(), ex.getCode());
        verify(cartMapper, never()).updateById(any(Cart.class));
    }

    @Test
    void update_emptyPayload_noopWithoutUpdate() {
        // #30 #11：quantity/selected 均为空时直接返回，不执行无意义 UPDATE
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(100L);
        exist.setProductId(10L);
        when(cartMapper.selectById(1L)).thenReturn(exist);

        service.update(1L, new Cart());
        service.update(1L, null);

        verify(cartMapper, never()).updateById(any(Cart.class));
    }

    // ==================== delete ====================

    @Test
    void delete_success() {
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(100L);
        when(cartMapper.selectById(1L)).thenReturn(exist);

        service.delete(1L);
        verify(cartMapper).deleteById(1L);
    }

    @Test
    void delete_notOwner_throws() {
        Cart exist = new Cart();
        exist.setId(1L);
        exist.setUserId(999L);
        when(cartMapper.selectById(1L)).thenReturn(exist);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.delete(1L));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getCode());
        verify(cartMapper, never()).deleteById(anyLong());
    }

    // ==================== listVO ====================

    @Test
    void listVO_mergesProductAndSkuInfo() {
        Cart c1 = new Cart();
        c1.setId(1L);
        c1.setProductId(10L);
        c1.setSkuId(5L);
        c1.setQuantity(2);
        c1.setSelected(1);
        Cart c2 = new Cart();
        c2.setId(2L);
        c2.setProductId(11L);
        c2.setSkuId(null);
        c2.setQuantity(1);
        c2.setSelected(0);
        Cart c3 = new Cart();
        c3.setId(3L);
        c3.setProductId(99L); // 商品已不存在 → 跳过
        c3.setQuantity(1);
        when(cartMapper.selectList(any())).thenReturn(Arrays.asList(c1, c2, c3));

        Product p1 = onlineProduct(10L, 50);
        p1.setName("Laptop");
        p1.setPrice(new BigDecimal("5999.00"));
        Product p2 = onlineProduct(11L, 8);
        p2.setName("Shirt");
        p2.setPrice(new BigDecimal("99.00"));
        when(productMapper.selectBatchIdsIncludeDeleted(any())).thenReturn(Arrays.asList(p1, p2));

        Sku sku = new Sku();
        sku.setId(5L);
        sku.setStock(10);
        sku.setPrice(new BigDecimal("6999.00"));
        sku.setSpecJson("{\"color\":\"Black\"}");
        when(skuMapper.selectBatchIds(any())).thenReturn(Collections.singletonList(sku));

        List<CartVO> vos = service.listVO();

        assertEquals(3, vos.size());
        CartVO v1 = vos.get(0);
        assertEquals(new BigDecimal("6999.00"), v1.getPrice()); // SKU 价覆盖商品价
        assertEquals(10, v1.getStock());
        assertTrue(v1.getStockEnough()); // SKU 库存 10 >= 数量 2
        CartVO v2 = vos.get(1);
        assertEquals(new BigDecimal("99.00"), v2.getPrice());
        assertEquals(8, v2.getStock()); // 无 SKU 时展示商品库存
        // CR-04 修复：无 SKU 行同样填充 stockEnough（库存 8 >= 数量 2）
        assertTrue(v2.getStockEnough());
        // #23：已删除商品不再静默跳过，返回失效行供用户删除
        CartVO v3 = vos.get(2);
        assertEquals(Boolean.FALSE, v3.getAvailable());
        assertEquals("商品已失效", v3.getAvailableReason());
        assertEquals(0, v3.getSelected());
    }

    @Test
    void listVO_parentCategoryDisabled_marksUnavailable() {
        // #32：直属分类启用但父级分类禁用时，购物车行同样标记失效
        Cart c = new Cart();
        c.setId(1L);
        c.setProductId(10L);
        c.setQuantity(1);
        c.setSelected(1);
        when(cartMapper.selectList(any())).thenReturn(Collections.singletonList(c));

        Product p = onlineProduct(10L, 50);
        p.setCategoryId(100L);
        when(productMapper.selectBatchIdsIncludeDeleted(any())).thenReturn(Collections.singletonList(p));

        CategoryMapper categoryMapper = mock(CategoryMapper.class);
        Category child = category(100L, 10L, 1);
        Category root = category(10L, 0L, 0);
        when(categoryMapper.selectBatchIds(any())).thenReturn(Arrays.asList(child), Arrays.asList(root));
        inject(service, "categoryMapper", categoryMapper);

        List<CartVO> vos = service.listVO();

        assertEquals(1, vos.size());
        assertEquals(Boolean.FALSE, vos.get(0).getAvailable());
        assertEquals("商品分类已下架", vos.get(0).getAvailableReason());
    }

    // ==================== selectAll（D-4 全选/反选） ====================

    @Test
    void selectAll_selectedOne_updatesAll() {
        // SA-01：selected=1 → 批量置 1，按当前用户过滤
        when(cartMapper.update(isNull(), any())).thenReturn(1);

        service.selectAll(1);

        verify(cartMapper).update(isNull(), any());
    }

    @Test
    void selectAll_unselectedZero_updatesAll() {
        // SA-02：selected=0 → 批量置 0
        when(cartMapper.update(isNull(), any())).thenReturn(1);

        service.selectAll(0);

        verify(cartMapper).update(isNull(), any());
    }

    @Test
    void selectAll_invalidValue_treatedAsZero() {
        // SA-03：selected=5（非法）→ 按 0 处理（幂等）
        when(cartMapper.update(isNull(), any())).thenReturn(1);

        service.selectAll(5);

        verify(cartMapper).update(isNull(), any());
    }

    @Test
    void selectAll_nullValue_treatedAsZero() {
        // SA-04：selected=null → 按 0 处理
        when(cartMapper.update(isNull(), any())).thenReturn(1);

        service.selectAll(null);

        verify(cartMapper).update(isNull(), any());
    }

    // ==================== helpers ====================

    private static Product onlineProduct(Long id, int stock) {
        Product p = new Product();
        p.setId(id);
        p.setStatus(1);
        p.setStock(stock);
        p.setIsDeleted(0);
        return p;
    }

    private static Category category(Long id, Long parentId, int status) {
        Category c = new Category();
        c.setId(id);
        c.setParentId(parentId);
        c.setStatus(status);
        c.setIsDeleted(0);
        return c;
    }

    private static Cart cartRow(Long id, Long productId, Long skuId, int quantity) {
        Cart c = new Cart();
        c.setId(id);
        c.setUserId(100L);
        c.setProductId(productId);
        c.setSkuId(skuId);
        c.setQuantity(quantity);
        c.setSelected(1);
        return c;
    }

    private static void inject(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
