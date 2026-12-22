package com.pzhu.mall.modules.product.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.enums.ProductStatus;
import com.pzhu.mall.modules.product.dto.ProductQueryDTO;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.service.ProductService;
import com.pzhu.mall.modules.shop.service.ShopService;
import com.pzhu.mall.modules.product.vo.ProductVO;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotEmpty;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Objects;

/**
 * 商家端商品管理控制器。
 */
@Tag(name = "商家商品管理")
@RestController
@RequestMapping("/api/merchant/products")
@RequireRole(2)
public class MerchantProductController {

    @Resource
    private com.pzhu.mall.common.idempotency.IdempotencyService idempotencyService;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MerchantProductController.class);

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 审计修复（P1-6）：单次批量操作上限，防止大事务长时间锁表 */
    private static final int MAX_BATCH_SIZE = 100;

    /**
     * 审计修复（P0-8）：{@code product.images} 是 MySQL JSON 列。
     * <p>前端误传空串或逗号分隔 URL（如 {@code "a.jpg,b.jpg"}）时，MySQL 无法解析 → 必报 500。
     * 兜底策略：空白串归一为 null；非空必须是合法 JSON 数组，否则抛 PARAM_ERROR（400 级可读错误）。</p>
     */
    private String normalizeImagesJson(String images) {
        if (images == null || images.isBlank()) {
            return null;
        }
        String trimmed = images.trim();
        try {
            com.fasterxml.jackson.databind.JsonNode node = JSON_MAPPER.readTree(trimmed);
            if (node == null || !node.isArray()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "商品图集 images 必须为 JSON 数组，例如 [\"url1\",\"url2\"]");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品图集 images 必须为合法 JSON 数组");
        }
        return trimmed;
    }

    /**
     * 第10批 P0：商品主图、图集 JSON 数组元素、SKU 图片统一走 ImageUrlValidator，
     * 阻断 javascript:、data: 与协议相对 //evil.com 等危险地址。
     */
    private String validateAndNormalizeImages(CreateProductDTO dto) {
        com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(dto.getMainImage(), "商品主图");
        String normalized = normalizeImagesJson(dto.getImages());
        if (normalized != null) {
            try {
                com.fasterxml.jackson.databind.JsonNode node = JSON_MAPPER.readTree(normalized);
                for (com.fasterxml.jackson.databind.JsonNode item : node) {
                    if (!item.isTextual()) {
                        throw new BusinessException(ErrorCode.PARAM_ERROR, "商品图集 images 元素必须为图片地址字符串");
                    }
                    com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(item.asText(), "商品图集图片");
                }
            } catch (BusinessException e) {
                throw e;
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "商品图集 images 解析失败");
            }
        }
        if (dto.getSkus() != null) {
            for (SkuDTO skuDto : dto.getSkus()) {
                if (skuDto != null) {
                    com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(skuDto.getImage(), "SKU图片");
                }
            }
        }
        return normalized;
    }

    @Resource
    private ProductService productService;

    @Resource
    private ShopService shopService;

    @Resource
    private org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    // F-01 修复：商家改库存后按差值调整 Redis 可售量（可选注入，未注入时回退删 key，
    // 懒加载已扣除未支付预留，两种方式均安全）
    @Resource
    private com.pzhu.mall.modules.order.component.StockService stockService;

    /**
     * L2-03 修复：库存变更后同步/失效 Redis 预扣 key。
     * <p>StockService 的库存 key（mall:stock:{skuId} / mall:stock:product:{productId}）
     * 由 DB 懒加载，此处删除 key 触发下次扣减时从 DB 重新加载，避免 Redis/DB 库存永久漂移。</p>
     */
    private void evictSimilarCache(Long productId) {
        if (stringRedisTemplate == null || productId == null) {
            return;
        }
        try {
            stringRedisTemplate.delete(com.pzhu.mall.common.config.RedisKeyPrefix.RECOMMEND
                    + ":similar:" + productId);
            stringRedisTemplate.delete(com.pzhu.mall.common.config.RedisKeyPrefix.RECOMMEND
                    + ":similar:empty:" + productId);
        } catch (Exception e) {
            log.warn("[商品] 清理相似推荐缓存失败 productId={}（24h TTL 兜底）", productId, e);
        }
    }

    private void evictStockRedisKey(Long skuId, Long productId) {
        try {
            if (skuId != null) {
                stringRedisTemplate.delete(com.pzhu.mall.common.config.RedisKeyPrefix.STOCK + ":" + skuId);
            }
            if (productId != null) {
                stringRedisTemplate.delete(com.pzhu.mall.common.config.RedisKeyPrefix.STOCK + ":product:" + productId);
            }
        } catch (Exception e) {
            // DE_MIGHT_IGNORE 修复：记录 debug（Redis 不可用时忽略，下次扣减从 DB 懒加载兜底）
            log.debug("[商品] 失效 Redis 库存 key 失败 skuId={} productId={}", skuId, productId, e);
        }
    }

    /**
     * F-01 修复：商家改库存后优先按差值调整 Redis 可售量（预留量天然保留），
     * 调整失败或 StockService 未注入时回退删 key（懒加载已扣除未支付预留，同样安全）。
     */
    private void adjustSkuStockOrEvict(Long skuId, int delta) {
        if (delta == 0) {
            return;
        }
        try {
            if (stockService != null) {
                stockService.adjustSkuStock(skuId, delta);
                return;
            }
        } catch (Exception e) {
            log.warn("[商品] Redis SKU 库存差值调整失败 skuId={} delta={}，回退失效 key（懒加载重算）", skuId, delta, e);
        }
        evictStockRedisKey(skuId, null);
    }

    /** F-01 修复：无 SKU 商品库存差值调整（口径同 {@link #adjustSkuStockOrEvict}）。 */
    private void adjustProductStockOrEvict(Long productId, int delta) {
        if (delta == 0) {
            return;
        }
        try {
            if (stockService != null) {
                stockService.adjustProductStock(productId, delta);
                return;
            }
        } catch (Exception e) {
            log.warn("[商品] Redis 商品库存差值调整失败 productId={} delta={}，回退失效 key（懒加载重算）", productId, delta, e);
        }
        evictStockRedisKey(null, productId);
    }

    @Operation(summary = "商家商品列表")
    @GetMapping
    public Result<PageResult<ProductVO>> list(ProductQueryDTO query) {
        Long merchantUserId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdOrThrow(merchantUserId);

        query.setShopId(shopId);
        return Result.success(productService.listPage(query));
    }

    @Operation(summary = "商品详情")
    @GetMapping("/{id}")
    public Result<ProductVO> detail(@PathVariable Long id) {
        ProductVO product = productService.getDetail(id);
        // 校验商品归属当前商家店铺
        Long merchantUserId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdOrThrow(merchantUserId);
        if (!Objects.equals(product.getShopId(), shopId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return Result.success(product);
    }

    /** 第7批 P2-11：由 SKU 列表汇总商品级库存（SUM）与最低价（MIN）。 */
    private void applySkuSummaryToProduct(Product product, List<SkuDTO> skus) {
        long totalStock = 0L;
        java.math.BigDecimal minPrice = null;
        for (SkuDTO s : skus) {
            if (s == null) {
                continue;
            }
            if (s.getStock() != null) {
                totalStock += s.getStock();
                // 第10批 P1：long 累加并校验不超 Integer.MAX_VALUE，防止 int 溢出变负数
                if (totalStock > Integer.MAX_VALUE) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "SKU 库存合计超过系统上限");
                }
            }
            if (s.getPrice() != null && (minPrice == null || s.getPrice().compareTo(minPrice) < 0)) {
                minPrice = s.getPrice();
            }
        }
        product.setStock((int) totalStock);
        if (minPrice != null) {
            product.setPrice(minPrice);
        }
    }

    @Operation(summary = "发布商品")
    @PostMapping
    public Result<ProductVO> create(@Validated @RequestBody CreateProductDTO dto) {
        Long merchantUserId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        validatePriceScale(dto);
        Long shopId = shopService.getMerchantShopIdOrThrow(merchantUserId);

        String normalizedImages = validateAndNormalizeImages(dto);
        Product product = new Product();
        product.setShopId(shopId);
        product.setCategoryId(dto.getCategoryId());
        product.setName(dto.getName());
        product.setMainImage(dto.getMainImage());
        product.setImages(normalizedImages);
        product.setDetail(dto.getDetail());
        product.setPrice(dto.getPrice());
        product.setOriginalPrice(dto.getOriginalPrice());
        product.setStock(dto.getStock());
        product.setStatus(ProductStatus.PENDING.getCode()); // 默认待审核
        product.setIsDeleted(0);

        // 构造 SKU 列表
        List<Sku> skuList = null;
        if (dto.getSkus() != null && !dto.getSkus().isEmpty()) {
            skuList = new ArrayList<>();
            for (SkuDTO skuDto : dto.getSkus()) {
                Sku sku = new Sku();
                sku.setSpecJson(skuDto.getSpecJson());
                sku.setPrice(skuDto.getPrice());
                sku.setStock(skuDto.getStock());
                sku.setImage(skuDto.getImage());
                skuList.add(sku);
            }
            // 第7批 P2-11：多规格商品库存汇总 SUM(sku.stock)、价格取 MIN(sku.price)
            applySkuSummaryToProduct(product, dto.getSkus());
        }

        // 使用事务保护创建商品和 SKU（#25 N-05：校验完成后占用幂等键，失败释放允许重试）
        if (idempotencyService != null) idempotencyService.check("product", merchantUserId);
        boolean ok = false;
        try {
            product = productService.createWithSkus(product, skuList);
            ok = true;
        } finally {
            if (!ok && idempotencyService != null) idempotencyService.release("product", merchantUserId);
        }

        return Result.success(productService.toVO(product));
    }

    @Operation(summary = "更新商品")
    @PutMapping("/{id}")
    @Transactional(rollbackFor = Exception.class)
    public Result<ProductVO> update(@PathVariable Long id, @Validated @RequestBody CreateProductDTO dto) {
        validatePriceScale(dto);
        Product product = productService.getProductMapper().selectById(id);
        if (product == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        Long merchantUserId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdOrThrow(merchantUserId);
        if (!Objects.equals(product.getShopId(), shopId)) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
        }

        String normalizedImages = validateAndNormalizeImages(dto);
        // F-02 修复：只更新可编辑列，禁止整行 updateById 覆盖并发支付扣减的 stock 与 sales。
        // stock 按"商家目标值 − 读取时账面值"的差值原子增减：商家打开编辑页期间卖出的
        // 库存不会被旧快照"复活"，销量列不参与本次更新。
        int oldProductStock = product.getStock() != null ? product.getStock() : 0;
        int targetStock = dto.getStock();
        java.math.BigDecimal targetPrice = dto.getPrice();
        // 第7批 P2-11：多规格商品自动汇总 SKU 库存与最低价
        if (dto.getSkus() != null && !dto.getSkus().isEmpty()) {
            Product summary = new Product();
            applySkuSummaryToProduct(summary, dto.getSkus());
            targetStock = summary.getStock();
            if (summary.getPrice() != null) {
                targetPrice = summary.getPrice();
            }
        }
        int stockDelta = targetStock - oldProductStock;
        // 安全修复：已上架商品被商家编辑后必须退回待审核（此前 ONLINE 编辑后仍保持上线，可绕过管理员审核）
        boolean backToPending = ProductStatus.of(product.getStatus()) == ProductStatus.ONLINE
                || ProductStatus.of(product.getStatus()) == ProductStatus.REJECTED;
        LambdaUpdateWrapper<Product> productUpdate = new LambdaUpdateWrapper<Product>()
                .eq(Product::getId, id)
                .set(Product::getCategoryId, dto.getCategoryId())
                .set(Product::getName, dto.getName())
                .set(Product::getPrice, targetPrice)
                .setSql("stock = GREATEST(stock + {0}, 0)", stockDelta);
        // 可空列仅在传值时更新，与原 updateById 的 NOT_NULL 策略口径一致（传空表示不修改）
        if (dto.getMainImage() != null) {
            productUpdate.set(Product::getMainImage, dto.getMainImage());
        }
        if (normalizedImages != null) {
            productUpdate.set(Product::getImages, normalizedImages);
        }
        if (dto.getDetail() != null) {
            productUpdate.set(Product::getDetail, dto.getDetail());
        }
        if (dto.getOriginalPrice() != null) {
            productUpdate.set(Product::getOriginalPrice, dto.getOriginalPrice());
        }
        if (backToPending) {
            productUpdate.set(Product::getStatus, ProductStatus.PENDING.getCode());
        }
        productService.getProductMapper().update(null, productUpdate);
        // 同步内存对象供响应 VO 使用（库存为商家目标值，并发扣减差异由下次读取校准）
        product.setCategoryId(dto.getCategoryId());
        product.setName(dto.getName());
        product.setMainImage(dto.getMainImage());
        product.setImages(normalizedImages);
        product.setDetail(dto.getDetail());
        product.setPrice(targetPrice);
        product.setOriginalPrice(dto.getOriginalPrice());
        product.setStock(targetStock);
        if (backToPending) {
            product.setStatus(ProductStatus.PENDING.getCode());
        }

        // F-01 修复：库存变更后按差值调整 Redis 可售量（失败回退删 key，懒加载重算）；
        // 审计修复（P1-4）：延迟到事务提交后执行，避免提交前调整被并发请求回填旧库存
        Long adjustProductId = product.getId();
        int adjustDelta = stockDelta;
        com.pzhu.mall.common.util.AfterCommitExecutor.run(
                () -> adjustProductStockOrEvict(adjustProductId, adjustDelta),
                "商品编辑后调整库存 productId=" + adjustProductId + " delta=" + adjustDelta);

        // 安全修复：SKU 增量更新，尽量复用旧 SKU 主键，避免"全删重建"导致：
        // 1) 未支付订单支付时按旧 skuId 扣库存失败（SKU 被软删除）；
        // 2) 退款/库存恢复时 findById 找不到旧 SKU；
        // 仅在客户端显式传 id 且归属本商品时原地更新，其余新增，未被引用的旧 SKU 才软删除
        LambdaQueryWrapper<Sku> skuQw = new LambdaQueryWrapper<>();
        skuQw.eq(Sku::getProductId, id).eq(Sku::getIsDeleted, 0);
        List<Sku> oldSkus = productService.getSkuMapper().selectList(skuQw);
        Map<Long, Sku> remainingOld = new HashMap<>();
        if (oldSkus != null) {
            for (Sku oldSku : oldSkus) {
                remainingOld.put(oldSku.getId(), oldSku);
            }
        }

        if (dto.getSkus() != null && !dto.getSkus().isEmpty()) {
            // 第8批 P1：非空 sku.id 必须唯一，防止同一旧 SKU 被重复消费或重复插入
            java.util.Set<Long> seenSkuIds = new java.util.HashSet<>();
            for (SkuDTO skuDto : dto.getSkus()) {
                if (skuDto != null && skuDto.getId() != null && !seenSkuIds.add(skuDto.getId())) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "SKU 列表存在重复的 SKU ID：" + skuDto.getId());
                }
            }
            for (SkuDTO skuDto : dto.getSkus()) {
                Sku existing = skuDto.getId() != null ? remainingOld.remove(skuDto.getId()) : null;
                if (existing != null) {
                    // F-02 修复：SKU 同样只更新可编辑列，stock 按差值原子增减，
                    // 避免整行覆盖并发支付扣减的库存
                    int oldSkuStock = existing.getStock() != null ? existing.getStock() : 0;
                    int skuDelta = skuDto.getStock() - oldSkuStock;
                    LambdaUpdateWrapper<Sku> skuUpdate = new LambdaUpdateWrapper<Sku>()
                            .eq(Sku::getId, existing.getId())
                            .set(Sku::getSpecJson, skuDto.getSpecJson())
                            .set(Sku::getPrice, skuDto.getPrice())
                            .setSql("stock = GREATEST(stock + {0}, 0)", skuDelta);
                    if (skuDto.getImage() != null) {
                        skuUpdate.set(Sku::getImage, skuDto.getImage());
                    }
                    productService.getSkuMapper().update(null, skuUpdate);
                    Long adjustSkuId = existing.getId();
                    int adjustSkuDelta = skuDelta;
                    com.pzhu.mall.common.util.AfterCommitExecutor.run(
                            () -> adjustSkuStockOrEvict(adjustSkuId, adjustSkuDelta),
                            "SKU 编辑后调整库存 skuId=" + adjustSkuId + " delta=" + adjustSkuDelta);
                } else {
                    Sku sku = new Sku();
                    sku.setProductId(product.getId());
                    sku.setSpecJson(skuDto.getSpecJson());
                    sku.setPrice(skuDto.getPrice());
                    sku.setStock(skuDto.getStock());
                    sku.setImage(skuDto.getImage());
                    sku.setIsDeleted(0);
                    productService.getSkuMapper().insert(sku);
                }
            }
        }
        // 未被本次提交保留的旧 SKU 软删除（历史订单明细仍保存快照，不影响查询）
        for (Sku oldSku : remainingOld.values()) {
            // 第6批 P0-1：逻辑删除走 deleteById，避免 setIsDeleted+updateById 被 @TableLogic 拦截
            productService.getSkuMapper().deleteById(oldSku.getId());
            // L2-03 修复：旧 SKU 库存 key 一并失效（审计修复 P1-4：延迟到事务提交后）
            Long evictOldSkuId = oldSku.getId();
            com.pzhu.mall.common.util.AfterCommitExecutor.run(
                    () -> evictStockRedisKey(evictOldSkuId, null),
                    "SKU 软删除后失效库存 key skuId=" + evictOldSkuId);
        }

        return Result.success(productService.toVO(product));
    }

    @Operation(summary = "批量上下架/删除")
    @PutMapping("/batch")
    // 第8批 P1：移除方法级事务，单商品独立提交，失败项记录后继续，避免吞异常导致整批回滚异常
    public Result<Map<String, Object>> batchOperate(@Validated @RequestBody BatchOperateDTO dto) {
        Long merchantUserId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = shopService.getMerchantShopIdOrThrow(merchantUserId);

        // 审计修复（P1-6）：非法 action 原实现不匹配任何分支，却仍执行 updateById 并计入成功
        String action = dto.getAction();
        if (!"on".equals(action) && !"off".equals(action) && !"delete".equals(action)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "不支持的操作类型：" + action);
        }
        // 审计修复（P1-6）：限制单次批量规模，避免大事务长时间锁表
        if (dto.getProductIds() == null || dto.getProductIds().size() > MAX_BATCH_SIZE) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单次批量操作最多支持 " + MAX_BATCH_SIZE + " 个商品");
        }

        List<String> failed = new ArrayList<>();
        int successCount = 0;
        for (Long productId : dto.getProductIds()) {
            Product product = productService.getProductMapper().selectById(productId);
            if (product == null || !Objects.equals(product.getShopId(), shopId)) {
                failed.add("商品 " + productId + " 不存在或不属于当前店铺");
                continue;
            }
            try {
                Integer targetStatus = null;
                if ("on".equals(action)) {
                    // H-02 修复：商家不得直接将商品置为 ONLINE（会绕过管理员审核）。
                    // "上架"仅表示提交审核：OFFLINE/REJECTED -> PENDING，最终上架由管理员审核完成。
                    ProductStatus st = ProductStatus.of(product.getStatus());
                    if (st == ProductStatus.ONLINE) {
                        failed.add("商品 " + productId + " 已上架，无需重复操作");
                        continue;
                    }
                    if (st == ProductStatus.PENDING) {
                        failed.add("商品 " + productId + " 已在待审核队列中");
                        continue;
                    }
                    targetStatus = ProductStatus.PENDING.getCode();
                } else if ("off".equals(action)) {
                    targetStatus = ProductStatus.OFFLINE.getCode();
                } else if ("delete".equals(action)) {
                    // 第6批 P0-1：逻辑删除走 deleteById（@TableLogic 会生成 UPDATE is_deleted=1）
                    productService.getProductMapper().deleteById(productId);
                }
                if (targetStatus != null) {
                    // F-02 修复：状态变更只更新 status 列，禁止整行 updateById 覆盖
                    // 并发支付扣减的 stock 与累加的 sales
                    productService.getProductMapper().update(null,
                            new LambdaUpdateWrapper<Product>()
                                    .set(Product::getStatus, targetStatus)
                                    .eq(Product::getId, productId)
                                    .eq(Product::getShopId, shopId));
                }

                // 第10批 P1：商品下架/删除后清理相似推荐缓存，防止下架商品继续被推荐
                if ("off".equals(action) || "delete".equals(action)) {
                    Long evictPid = productId;
                    com.pzhu.mall.common.util.AfterCommitExecutor.run(
                            () -> evictSimilarCache(evictPid),
                            "商品下架/删除后清理相似推荐缓存 productId=" + evictPid);
                    if ("delete".equals(action)) {
                        // 审计修复（P1-6）：删除商品必须级联软删其全部 SKU，
                    // 否则 SKU 仍可被加购/下单；并在事务提交后失效商品与各 SKU 的库存缓存
                    List<Sku> skus = productService.getSkuMapper().selectList(
                            new LambdaQueryWrapper<Sku>()
                                    .eq(Sku::getProductId, productId)
                                    .eq(Sku::getIsDeleted, 0));
                    if (skus != null) {
                        for (Sku sku : skus) {
                            productService.getSkuMapper().deleteById(sku.getId());
                            Long evictSkuId = sku.getId();
                            com.pzhu.mall.common.util.AfterCommitExecutor.run(
                                    () -> evictStockRedisKey(evictSkuId, null),
                                    "商品删除后失效 SKU 库存 key skuId=" + evictSkuId);
                        }
                    }
                    Long evictProductId = productId;
                    com.pzhu.mall.common.util.AfterCommitExecutor.run(
                            () -> evictStockRedisKey(null, evictProductId),
                            "商品删除后失效商品库存 key productId=" + evictProductId);
                    }
                }
                successCount++;
            } catch (RuntimeException e) {
                // P-05 修复：记录异常栈，避免批量操作失败根因不可查；单条失败不阻断其余条目
                log.error("[商品] 批量操作失败 productId={} action={}", productId, action, e);
                failed.add("商品 " + productId + " 操作失败");
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("success", successCount);
        result.put("failed", failed);
        result.put("failedCount", failed.size());
        return Result.success(result);
    }

    // ---- DTOs ----

    public static class SkuDTO {
        /** 可选：编辑已有 SKU 时传其 ID，服务端原地更新以保留主键（未传则视作新增 SKU） */
        private Long id;
        // 审计修复（P1-13）：sku.spec_json 为 VARCHAR(500) NOT NULL，补 @NotBlank 并与列宽对齐
        @javax.validation.constraints.NotBlank(message = "SKU规格描述不能为空")
        @javax.validation.constraints.Size(max = 500, message = "SKU规格描述最长500字符")
        private String specJson;
        // P-04 修复：SKU 价格/库存非负校验（此前可 null/负值入库）
        @javax.validation.constraints.NotNull(message = "SKU价格不能为空")
        @javax.validation.constraints.DecimalMin(value = "0.01", message = "SKU价格必须大于0")
        private java.math.BigDecimal price;
        @javax.validation.constraints.NotNull(message = "SKU库存不能为空")
        @javax.validation.constraints.Min(value = 0, message = "SKU库存不能为负")
        private Integer stock;
        // 审计修复（P1-13）：sku.image 为 VARCHAR(255)，原 500 会触发 Data too long
        @javax.validation.constraints.Size(max = 255, message = "SKU图片URL最长255字符")
        private String image;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getSpecJson() { return specJson; }
        public void setSpecJson(String specJson) { this.specJson = specJson; }
        public java.math.BigDecimal getPrice() { return price; }
        public void setPrice(java.math.BigDecimal price) { this.price = price; }
        public Integer getStock() { return stock; }
        public void setStock(Integer stock) { this.stock = stock; }
        public String getImage() { return image; }
        public void setImage(String image) { this.image = image; }
    }

    // #25 L-9：商品价格/SKU 价格最多两位小数
    private static void requireMoneyScale(java.math.BigDecimal value, String label) {
        if (value != null && value.stripTrailingZeros().scale() > 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "最多保留两位小数");
        }
    }

    private static void validatePriceScale(CreateProductDTO dto) {
        if (dto == null) return;
        requireMoneyScale(dto.getPrice(), "商品价格");
        requireMoneyScale(dto.getOriginalPrice(), "原价");
        if (dto.getSkus() != null) {
            for (SkuDTO s : dto.getSkus()) {
                if (s != null) requireMoneyScale(s.getPrice(), "SKU 价格");
            }
        }
    }

    public static class CreateProductDTO {
        @NotNull
        private Long categoryId;
        @NotBlank
        @Size(max = 200, message = "商品名称最长200字符")
        private String name;
        // 审计修复（P1-13）：product.main_image 为 VARCHAR(255)，原 500 会触发 Data too long
        @Size(max = 255, message = "主图URL最长255字符")
        private String mainImage;
        @Size(max = 4000, message = "商品图集JSON最长4000字符")
        private String images;
        @Size(max = 20000, message = "商品详情最长20000字符")
        private String detail;
        @NotNull
        @javax.validation.constraints.DecimalMin(value = "0.01", message = "价格必须大于0")
        private java.math.BigDecimal price;
        @javax.validation.constraints.DecimalMin(value = "0", message = "原价不能为负")
        private java.math.BigDecimal originalPrice;
        @NotNull
        @javax.validation.constraints.Min(value = 0, message = "库存不能为负")
        private Integer stock;
        // 审计修复（P1-5）：补 @Valid，使嵌套 SKU 的约束（价格/库存/规格）真正生效
        @javax.validation.Valid
        private List<SkuDTO> skus;

        public Long getCategoryId() { return categoryId; }
        public void setCategoryId(Long categoryId) { this.categoryId = categoryId; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getMainImage() { return mainImage; }
        public void setMainImage(String mainImage) { this.mainImage = mainImage; }
        public String getImages() { return images; }
        public void setImages(String images) { this.images = images; }
        public String getDetail() { return detail; }
        public void setDetail(String detail) { this.detail = detail; }
        public java.math.BigDecimal getPrice() { return price; }
        public void setPrice(java.math.BigDecimal price) { this.price = price; }
        public java.math.BigDecimal getOriginalPrice() { return originalPrice; }
        public void setOriginalPrice(java.math.BigDecimal originalPrice) { this.originalPrice = originalPrice; }
        public Integer getStock() { return stock; }
        public void setStock(Integer stock) { this.stock = stock; }
        public List<SkuDTO> getSkus() { return skus; }
        public void setSkus(List<SkuDTO> skus) { this.skus = skus; }
    }

    public static class BatchOperateDTO {
        @NotEmpty
        private List<Long> productIds;
        @NotBlank
        private String action; // on / off / delete

        public List<Long> getProductIds() { return productIds; }
        public void setProductIds(List<Long> productIds) { this.productIds = productIds; }
        public String getAction() { return action; }
        public void setAction(String action) { this.action = action; }
    }
}
