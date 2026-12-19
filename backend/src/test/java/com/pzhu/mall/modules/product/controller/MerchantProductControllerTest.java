package com.pzhu.mall.modules.product.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.service.ProductService;
import com.pzhu.mall.modules.product.vo.ProductVO;
import com.pzhu.mall.modules.shop.service.ShopService;
import com.pzhu.mall.security.LoginUserContext;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * MerchantProductController 单元测试（商家商品发布/列表/批量操作）。
 */
class MerchantProductControllerTest {

    private ProductService productService;
    private ShopService shopService;
    private StringRedisTemplate stringRedisTemplate;
    private MerchantProductController controller;

    @BeforeAll
    static void initTableInfo() {
        if (!TableInfoHelper.getTableInfos().stream()
                .anyMatch(t -> t.getEntityType() == Product.class)) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), Product.class);
        }
    }

    @BeforeEach
    void setUp() {
        productService = mock(ProductService.class);
        shopService = mock(ShopService.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        controller = new MerchantProductController();
        inject(controller, "productService", productService);
        inject(controller, "shopService", shopService);
        inject(controller, "stringRedisTemplate", stringRedisTemplate);
        LoginUserContext.set(200L, 2);
        when(shopService.getMerchantShopIdOrThrow(200L)).thenReturn(1L);
    }

    @AfterEach
    void tearDown() {
        LoginUserContext.clear();
    }

    @Test
    void create_withSkus_setsPendingStatus() {
        MerchantProductController.CreateProductDTO dto = new MerchantProductController.CreateProductDTO();
        dto.setCategoryId(1L);
        dto.setName("新商品");
        dto.setPrice(new BigDecimal("99"));
        dto.setStock(10);
        MerchantProductController.SkuDTO skuDto = new MerchantProductController.SkuDTO();
        skuDto.setSpecJson("{\"颜色\":\"黑\"}");
        skuDto.setPrice(new BigDecimal("99"));
        skuDto.setStock(10);
        dto.setSkus(Collections.singletonList(skuDto));

        Product created = new Product();
        created.setId(1L);
        when(productService.createWithSkus(any(), any())).thenReturn(created);
        ProductVO vo = new ProductVO();
        vo.setId(1L);
        when(productService.toVO(created)).thenReturn(vo);

        Result<ProductVO> result = controller.create(dto);

        assertEquals(1L, result.getData().getId());
        // 商品归属商家店铺 + 默认待审核
        verify(productService).createWithSkus(argThat(p -> p.getShopId() == 1L && p.getStatus() == 2), any());
    }

    @Test
    void create_withoutSkus_createsProductOnly() {
        MerchantProductController.CreateProductDTO dto = new MerchantProductController.CreateProductDTO();
        dto.setCategoryId(1L);
        dto.setName("无SKU商品");
        dto.setPrice(new BigDecimal("50"));
        dto.setStock(5);
        dto.setSkus(null);

        Product created = new Product();
        created.setId(2L);
        when(productService.createWithSkus(any(), any())).thenReturn(created);
        when(productService.toVO(any())).thenReturn(new ProductVO());

        assertDoesNotThrow(() -> controller.create(dto));
        verify(productService).createWithSkus(any(), isNull());
    }

    @Test
    void list_delegatesToService() {
        com.pzhu.mall.modules.product.dto.ProductQueryDTO query =
                new com.pzhu.mall.modules.product.dto.ProductQueryDTO();
        when(productService.listPage(any())).thenReturn(
                new com.pzhu.mall.common.result.PageResult<>(0L, 1L, 10L, 0L, Collections.emptyList()));

        var result = controller.list(query);

        assertNotNull(result.getData());
        verify(productService).listPage(any());
    }

    // ==================== 审计修复（P0-8）：images JSON 校验 ====================

    @Test
    void create_blankImages_normalizedToNull() {
        // 空白串归一为 null（MySQL JSON 列不接受空串，原实现必报 500）
        MerchantProductController.CreateProductDTO dto = baseDto();
        dto.setImages("   ");

        Product created = new Product();
        created.setId(3L);
        when(productService.createWithSkus(any(), any())).thenReturn(created);
        when(productService.toVO(any())).thenReturn(new ProductVO());

        controller.create(dto);

        verify(productService).createWithSkus(argThat(p -> p.getImages() == null), any());
    }

    @Test
    void create_validJsonArrayImages_kept() {
        MerchantProductController.CreateProductDTO dto = baseDto();
        dto.setImages("[\"https://cdn.example.com/a.jpg\",\"/b.jpg\"]");

        Product created = new Product();
        created.setId(4L);
        when(productService.createWithSkus(any(), any())).thenReturn(created);
        when(productService.toVO(any())).thenReturn(new ProductVO());

        controller.create(dto);

        verify(productService).createWithSkus(
                argThat(p -> "[\"https://cdn.example.com/a.jpg\",\"/b.jpg\"]".equals(p.getImages())), any());
    }

    @Test
    void create_unsafeImageUrl_throwsParamError() {
        // 第10批 P0：主图/图集/SKU 图片必须通过 ImageUrlValidator（拒绝 javascript: 与协议相对 //）
        MerchantProductController.CreateProductDTO dto1 = baseDto();
        dto1.setMainImage("javascript:alert(1)");
        assertEquals(ErrorCode.PARAM_ERROR.getCode(),
                assertThrows(BusinessException.class, () -> controller.create(dto1)).getCode());

        MerchantProductController.CreateProductDTO dto2 = baseDto();
        dto2.setImages("[\"//evil.com/x.jpg\"]");
        assertEquals(ErrorCode.PARAM_ERROR.getCode(),
                assertThrows(BusinessException.class, () -> controller.create(dto2)).getCode());

        MerchantProductController.CreateProductDTO dto3 = baseDto();
        MerchantProductController.SkuDTO sku = new MerchantProductController.SkuDTO();
        sku.setSpecJson("颜色:红");
        sku.setPrice(new BigDecimal("10"));
        sku.setStock(5);
        sku.setImage("javascript:alert(2)");
        dto3.setSkus(java.util.List.of(sku));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(),
                assertThrows(BusinessException.class, () -> controller.create(dto3)).getCode());
        verify(productService, never()).createWithSkus(any(), any());
    }

    @Test
    void create_commaSeparatedImages_throwsParamError() {
        // 逗号分隔 URL 不是合法 JSON 数组 → 可读业务异常（不再写库报 500）
        MerchantProductController.CreateProductDTO dto = baseDto();
        dto.setImages("a.jpg,b.jpg");

        BusinessException ex = assertThrows(BusinessException.class, () -> controller.create(dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(productService, never()).createWithSkus(any(), any());
    }

    @Test
    void create_jsonObjectImages_throwsParamError() {
        // 合法 JSON 但不是数组 → 同样拒绝
        MerchantProductController.CreateProductDTO dto = baseDto();
        dto.setImages("{\"url\":\"a.jpg\"}");

        BusinessException ex = assertThrows(BusinessException.class, () -> controller.create(dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(productService, never()).createWithSkus(any(), any());
    }

    @Test
    void update_invalidImages_throwsParamError() {
        var productMapper = mock(com.pzhu.mall.modules.product.mapper.ProductMapper.class);
        when(productService.getProductMapper()).thenReturn(productMapper);
        Product existing = new Product();
        existing.setId(9L);
        existing.setShopId(1L);
        existing.setStatus(1);
        when(productMapper.selectById(9L)).thenReturn(existing);

        MerchantProductController.CreateProductDTO dto = baseDto();
        dto.setImages("a.jpg,b.jpg");

        BusinessException ex = assertThrows(BusinessException.class, () -> controller.update(9L, dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(productMapper, never()).updateById(any());
    }

    @Test
    void update_removedOldSku_usesDeleteById_notUpdateById() {
        // 第6批 P0-1：编辑移除旧 SKU 必须走 deleteById 触发逻辑删除，禁止 setIsDeleted+updateById
        var productMapper = mock(com.pzhu.mall.modules.product.mapper.ProductMapper.class);
        var skuMapper = mock(com.pzhu.mall.modules.product.mapper.SkuMapper.class);
        when(productService.getProductMapper()).thenReturn(productMapper);
        when(productService.getSkuMapper()).thenReturn(skuMapper);
        Product existing = new Product();
        existing.setId(9L);
        existing.setShopId(1L);
        existing.setStatus(1);
        when(productMapper.selectById(9L)).thenReturn(existing);

        com.pzhu.mall.modules.product.entity.Sku oldSku = new com.pzhu.mall.modules.product.entity.Sku();
        oldSku.setId(88L);
        oldSku.setProductId(9L);
        oldSku.setIsDeleted(0);
        when(skuMapper.selectList(any())).thenReturn(List.of(oldSku));

        MerchantProductController.CreateProductDTO dto = baseDto();
        // 本次未提交任何旧 SKU id → 旧 SKU 视为被移除
        dto.setSkus(Collections.emptyList());

        assertDoesNotThrow(() -> controller.update(9L, dto));
        verify(skuMapper).deleteById(88L);
        verify(skuMapper, never()).updateById(any());
    }

    private static MerchantProductController.CreateProductDTO baseDto() {
        MerchantProductController.CreateProductDTO dto = new MerchantProductController.CreateProductDTO();
        dto.setCategoryId(1L);
        dto.setName("测试商品");
        dto.setPrice(new BigDecimal("99"));
        dto.setStock(10);
        return dto;
    }

    // ==================== 第 3 批 P1：批量操作与嵌套校验 ====================

    @Test
    void batchOperate_invalidAction_throwsParamError() {
        // P1-6：非法 action 原实现不匹配任何分支却仍执行 updateById 并计入成功
        var productMapper = mock(com.pzhu.mall.modules.product.mapper.ProductMapper.class);
        when(productService.getProductMapper()).thenReturn(productMapper);

        var dto = new MerchantProductController.BatchOperateDTO();
        dto.setAction("publish");
        dto.setProductIds(List.of(1L));

        BusinessException ex = assertThrows(BusinessException.class, () -> controller.batchOperate(dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(productMapper, never()).updateById(any());
    }

    @Test
    void batchOperate_tooManyIds_throwsParamError() {
        // P1-6：单次批量上限 100，防止大事务长时间锁表
        var dto = new MerchantProductController.BatchOperateDTO();
        dto.setAction("off");
        dto.setProductIds(java.util.stream.LongStream.rangeClosed(1, 101).boxed().toList());

        BusinessException ex = assertThrows(BusinessException.class, () -> controller.batchOperate(dto));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        verify(productService, never()).getProductMapper();
    }

    @Test
    void batchOperate_delete_cascadesSkuSoftDeleteAndEvictsStock() {
        // P1-6：删除商品必须级联软删 SKU，并在提交后失效商品/SKU 库存缓存
        var productMapper = mock(com.pzhu.mall.modules.product.mapper.ProductMapper.class);
        var skuMapper = mock(com.pzhu.mall.modules.product.mapper.SkuMapper.class);
        when(productService.getProductMapper()).thenReturn(productMapper);
        when(productService.getSkuMapper()).thenReturn(skuMapper);

        Product product = new Product();
        product.setId(1L);
        product.setShopId(1L);
        product.setStatus(1);
        when(productMapper.selectById(1L)).thenReturn(product);

        com.pzhu.mall.modules.product.entity.Sku sku = new com.pzhu.mall.modules.product.entity.Sku();
        sku.setId(5L);
        sku.setProductId(1L);
        sku.setIsDeleted(0);
        when(skuMapper.selectList(any())).thenReturn(List.of(sku));

        var dto = new MerchantProductController.BatchOperateDTO();
        dto.setAction("delete");
        dto.setProductIds(List.of(1L));

        var result = controller.batchOperate(dto);

        // 第6批 P0-1：isDeleted 为 @TableLogic 字段，必须走 deleteById 触发逻辑删除，禁止 setIsDeleted+updateById
        verify(productMapper).deleteById(1L);
        verify(productMapper, never()).updateById(any());
        verify(skuMapper).deleteById(5L);
        verify(skuMapper, never()).updateById(any());
        // 无活跃事务时 AfterCommitExecutor 立即执行 → 库存缓存键被清理
        verify(stringRedisTemplate).delete(com.pzhu.mall.common.config.RedisKeyPrefix.STOCK + ":5");
        verify(stringRedisTemplate).delete(com.pzhu.mall.common.config.RedisKeyPrefix.STOCK + ":product:1");
        assertEquals(1, result.getData().get("success"));
    }

    @Test
    void createProductDTO_skus_hasValidAnnotation() throws Exception {
        // P1-5：嵌套 SKU 列表必须标 @Valid，否则 SKU 的价格/库存/规格约束不会生效
        var field = MerchantProductController.CreateProductDTO.class.getDeclaredField("skus");
        assertNotNull(field.getAnnotation(javax.validation.Valid.class),
                "CreateProductDTO.skus 必须标注 @Valid");
    }

    @Test
    void skuDTO_specJson_hasNotBlankAndSize() throws Exception {
        // P1-13：sku.spec_json 为 VARCHAR(500) NOT NULL
        var field = MerchantProductController.SkuDTO.class.getDeclaredField("specJson");
        assertNotNull(field.getAnnotation(javax.validation.constraints.NotBlank.class));
        var size = field.getAnnotation(javax.validation.constraints.Size.class);
        assertNotNull(size);
        assertEquals(500, size.max());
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
