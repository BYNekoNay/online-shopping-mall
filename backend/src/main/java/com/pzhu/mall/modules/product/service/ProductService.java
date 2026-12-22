package com.pzhu.mall.modules.product.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.enums.ProductStatus;
import com.pzhu.mall.modules.product.dto.ProductQueryDTO;
import com.pzhu.mall.modules.product.entity.Category;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.CategoryMapper;
import com.pzhu.mall.modules.product.mapper.ReviewMapper;
import com.pzhu.mall.modules.behavior.service.BehaviorService;
import com.pzhu.mall.modules.product.vo.ProductVO;
import com.pzhu.mall.modules.product.vo.SkuVO;
import com.pzhu.mall.modules.product.vo.CategoryVO;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import com.pzhu.mall.modules.statistics.mapper.SearchHistoryMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 商品服务。
 */
@Service
public class ProductService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProductService.class);

    @Resource
    private ProductMapper productMapper;

    @Resource
    private CategoryMapper categoryMapper;

    @Resource
    private SkuMapper skuMapper;

    @Resource
    private SearchHistoryMapper searchHistoryMapper;

    @Resource
    private com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper userBehaviorMapper;

    @Resource
    private BehaviorService behaviorService;

    @Resource
    private com.pzhu.mall.modules.marketing.service.PromotionService promotionService;

    // FRONT-QA-02 修复：填充商品真实评分（review 表动态聚合）
    @Resource
    private ReviewMapper reviewMapper;

    public ProductMapper getProductMapper() {
        return productMapper;
    }

    public SkuMapper getSkuMapper() {
        return skuMapper;
    }

    /**
     * 创建商品及其 SKU 列表（事务保护）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Product createWithSkus(Product product, List<com.pzhu.mall.modules.product.entity.Sku> skus) {
        productMapper.insert(product);
        if (skus != null && !skus.isEmpty()) {
            for (com.pzhu.mall.modules.product.entity.Sku sku : skus) {
                sku.setProductId(product.getId());
                sku.setIsDeleted(0);
                skuMapper.insert(sku);
            }
        }
        return product;
    }

    /**
     * 分页查询商品列表（批量加载 Category 和 SKU 消除 N+1）。
     * <p>商家/管理视角：不过滤店铺状态，商家在自家店铺被冻结后仍能看到并管理自家商品。</p>
     */
    public PageResult<ProductVO> listPage(ProductQueryDTO query) {
        return listPage(query, false);
    }

    /**
     * 分页查询商品列表。
     *
     * @param consumerView true=消费者视角（F-15：过滤冻结/已删店铺的商品，与详情/下单口径统一；
     *                     原实现列表不查店铺状态，冻结店铺商品仍出现在搜索结果，点详情才报错）；
     *                     false=商家/管理视角（不过滤店铺状态）
     */
    public PageResult<ProductVO> listPage(ProductQueryDTO query, boolean consumerView) {
        LambdaQueryWrapper<Product> qw = new LambdaQueryWrapper<>();
        qw.eq(Product::getIsDeleted, 0);
        if (consumerView) {
            applyActiveShopFilter(qw);
            // #22：禁用/已删除分类（含父级分类被禁用）下的商品在消费者搜索列表不可见
            qw.apply("category_id NOT IN (SELECT c.id FROM category c LEFT JOIN category p ON p.id = c.parent_id " +
                    "WHERE c.is_deleted = 0 AND (c.status <> 1 OR (p.id IS NOT NULL AND p.is_deleted = 0 AND p.status <> 1)))");
        }

        if (query.getCategoryId() != null) {
            // 审计修复（P0-7）：商城一级分类点击恒返回 0 商品——商品实际挂在二级分类下，
            // 原实现仅 category_id = 一级分类ID 精确匹配。改为展开子分类（parent_id = categoryId）
            // 并与自身合并后用 IN 查询。
            List<Long> categoryIds = new ArrayList<>();
            categoryIds.add(query.getCategoryId());
            List<Category> children = categoryMapper.selectList(
                    new LambdaQueryWrapper<Category>()
                            .select(Category::getId)
                            .eq(Category::getParentId, query.getCategoryId())
                            .eq(Category::getIsDeleted, 0)
            );
            if (children != null) {
                for (Category child : children) {
                    if (child != null && child.getId() != null) {
                        categoryIds.add(child.getId());
                    }
                }
            }
            qw.in(Product::getCategoryId, categoryIds);
        }
        if (query.getShopId() != null) {
            qw.eq(Product::getShopId, query.getShopId());
        }
        if (query.getStatus() != null) {
            qw.eq(Product::getStatus, query.getStatus());
        }
        if (query.getKeyword() != null && !query.getKeyword().isEmpty()) {
            // 审计修复（P2）：LIKE 关键词转义 \ % _，避免通配符导致结果失真或放大查询
            qw.like(Product::getName, com.pzhu.mall.common.util.SqlLikeUtils.escape(query.getKeyword()));
            // P-08 修复：仅首页搜索记录历史，翻页不再重复写入（此前每条分页都记录导致重复）
            if (query.getPageNum() == null || query.getPageNum() <= 1) {
                recordSearchHistory(query.getKeyword());
            }
        }
        if (query.getMinPrice() != null) {
            qw.ge(Product::getPrice, query.getMinPrice());
        }
        if (query.getMaxPrice() != null) {
            qw.le(Product::getPrice, query.getMaxPrice());
        }
        // FRONT-QA-01 修复：排序构造——未传 sort（或传 new）时按创建时间倒序；
        // 传销量/价格排序时仅按该字段排序（此前 create_time 恒为主排序，销量/价格排序被覆盖而失效）
        if (query.getSort() == null || query.getSort().isEmpty() || "new".equals(query.getSort())) {
            qw.orderByDesc(Product::getCreateTime);
        } else if ("sales".equals(query.getSort())) {
            qw.orderByDesc(Product::getSales);
        } else if ("price_asc".equals(query.getSort())) {
            qw.orderByAsc(Product::getPrice);
        } else if ("price_desc".equals(query.getSort())) {
            qw.orderByDesc(Product::getPrice);
        } else {
            qw.orderByDesc(Product::getCreateTime);
        }

        // 审计修复（P2）：分页参数空值/下界保护（pageNum>=1，pageSize∈[1,100]）
        int safePageNum = com.pzhu.mall.common.util.SqlLikeUtils.safePageNum(query.getPageNum());
        int safePageSize = com.pzhu.mall.common.util.SqlLikeUtils.safePageSize(query.getPageSize(), 10);
        Page<Product> page = new Page<>(safePageNum, safePageSize);
        Page<Product> result = productMapper.selectPage(page, qw);

        // m3 修复：批量加载 Category 和 SKU，消除 N+1 查询
        java.util.Set<Long> categoryIds = result.getRecords().stream()
                .map(Product::getCategoryId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        java.util.Map<Long, String> categoryNameMap = new HashMap<>();
        if (!categoryIds.isEmpty()) {
            List<Category> categories = categoryMapper.selectBatchIds(categoryIds);
            for (Category c : categories) {
                categoryNameMap.put(c.getId(), c.getName());
            }
        }

        java.util.Set<Long> productIds = result.getRecords().stream()
                .map(Product::getId)
                .collect(Collectors.toSet());
        java.util.Map<Long, List<com.pzhu.mall.modules.product.entity.Sku>> skuMap;
        if (!productIds.isEmpty()) {
            var skuQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.product.entity.Sku>();
            skuQw.in(com.pzhu.mall.modules.product.entity.Sku::getProductId, productIds)
                 .eq(com.pzhu.mall.modules.product.entity.Sku::getIsDeleted, 0);
            List<com.pzhu.mall.modules.product.entity.Sku> allSkus = skuMapper.selectList(skuQw);
            skuMap = allSkus.stream()
                    .collect(Collectors.groupingBy(com.pzhu.mall.modules.product.entity.Sku::getProductId));
        } else {
            skuMap = new HashMap<>();
        }

        List<ProductVO> voList = result.getRecords().stream()
                .map(p -> toVO(p, categoryNameMap.get(p.getCategoryId()), skuMap.get(p.getId())))
                .collect(Collectors.toList());

        // FRONT-QA-02 修复：批量填充真实商品评分（review 表聚合，避免 N+1）
        fillRating(voList);

        return new PageResult<>(result.getTotal(), safePageNum, safePageSize, result.getPages(), voList);
    }

    @Resource
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;

    /**
     * F-15 修复：消费者列表仅保留营业中店铺（status=1 且未删除）的商品。
     * <p>店铺量级小，一次查出营业店铺 ID 集合后以 IN 条件过滤；无营业店铺时以恒假条件返回空页，
     * 避免空 IN 生成非法 SQL。shopMapper 未注入（单测手工装配）时跳过过滤，保持既有装配方式兼容。</p>
     */
    private void applyActiveShopFilter(LambdaQueryWrapper<Product> qw) {
        if (shopMapper == null) {
            return;
        }
        List<com.pzhu.mall.modules.shop.entity.Shop> activeShops = shopMapper.selectList(
                new LambdaQueryWrapper<com.pzhu.mall.modules.shop.entity.Shop>()
                        .select(com.pzhu.mall.modules.shop.entity.Shop::getId)
                        .eq(com.pzhu.mall.modules.shop.entity.Shop::getStatus, 1)
                        .eq(com.pzhu.mall.modules.shop.entity.Shop::getIsDeleted, 0));
        List<Long> activeShopIds = activeShops == null ? List.of() : activeShops.stream()
                .map(com.pzhu.mall.modules.shop.entity.Shop::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (activeShopIds.isEmpty()) {
            qw.apply("1 = 0");
        } else {
            qw.in(Product::getShopId, activeShopIds);
        }
    }

    /**
     * 商品详情（消费者视角：校验 ONLINE + 记浏览行为）。
     * <p>P-01/P-03 修复：拆分消费者与商家/管理员视角——
     * 消费者端直链下架/待审核商品返回下架错误；商家/管理员查看自家商品详情放行且不记浏览行为（避免污染推荐矩阵）。</p>
     */
    public ProductVO getDetail(Long productId) {
        return getDetail(productId, false);
    }

    /**
     * 商品详情。
     *
     * @param consumerView true=消费者视角（校验 ONLINE、记浏览行为）；false=商家/管理端视角（放行、不记行为）
     */
    public ProductVO getDetail(Long productId, boolean consumerView) {
        Product product = productMapper.selectById(productId);
        if (product == null || product.getIsDeleted() == 1) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
        }
        // P-01 修复：消费者视角下，非上架商品（下架/待审核/已拒绝）通过直链访问返回下架错误
        // L-33 修复：查看场景改用 PRODUCT_OFFLINE(30002)，原 PRODUCT_OFFLINE_ORDER(40002)
        // 文案为"无法下单"，与"查看下架商品"语义错位（下单场景仍用 40002）
        if (consumerView && ProductStatus.of(product.getStatus()) != ProductStatus.ONLINE) {
            throw new BusinessException(ErrorCode.PRODUCT_OFFLINE);
        }
        // 第11批 P1：消费者浏览链路校验店铺营业状态（冻结店铺商品视为下架）
        // F-15 修复：店铺查不到（已删除/数据异常）同样视为下架。原实现 shop==null 时放行，
        // 且 isDeleted==1 分支在逻辑删除下 selectById 恒返回 null 而成为死分支，删除店铺商品仍可直链查看
        if (consumerView && shopMapper != null) {
            var shop = product.getShopId() != null ? shopMapper.selectById(product.getShopId()) : null;
            if (shop == null || Integer.valueOf(1).equals(shop.getIsDeleted())
                    || !Integer.valueOf(1).equals(shop.getStatus())) {
                throw new BusinessException(ErrorCode.PRODUCT_OFFLINE);
            }
        }
        // #22：消费者视角校验分类状态（含父级分类，禁用/已删除分类下商品直链不可见、不可购）
        if (consumerView && product.getCategoryId() != null && !isCategoryActive(product.getCategoryId())) {
            throw new BusinessException(ErrorCode.PRODUCT_OFFLINE);
        }
        ProductVO vo = toVO(product);

        // 注入当前命中的生效促销
        List<com.pzhu.mall.modules.marketing.entity.Promotion> promotions = promotionService.matchActive(product.getShopId());
        if (!promotions.isEmpty()) {
            vo.setActivePromotion(promotions.get(0));
        }

        // P-03 修复：仅消费者视角记录浏览行为（商家/管理员看详情不污染推荐数据）
        if (consumerView) {
            Long currentUserId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
            if (currentUserId != null) {
                behaviorService.record(currentUserId, productId, 1);
            }
        }

        return vo;
    }

    /** #22：分类自身及所有父级均未删除且启用。 */
    private boolean isCategoryActive(Long categoryId) {
        java.util.Set<Long> visited = new java.util.HashSet<>();
        Long cursor = categoryId;
        while (cursor != null && cursor != 0L && visited.add(cursor)) {
            Category c = categoryMapper.selectById(cursor);
            if (c == null) {
                return true;
            }
            if (Integer.valueOf(1).equals(c.getIsDeleted()) || !Integer.valueOf(1).equals(c.getStatus())) {
                return false;
            }
            cursor = c.getParentId();
        }
        return true;
    }

    public ProductVO toVO(Product product) {
        if (product == null) {
            return null;
        }
        ProductVO vo = toVO(product, null, null);
        // FRONT-QA-02 修复：单品详情填充真实评分（review 表聚合）
        if (product.getId() != null) {
            Double avg = reviewMapper.avgRatingByProductId(product.getId());
            if (avg != null) {
                vo.setRating(java.math.BigDecimal.valueOf(avg).setScale(1, java.math.RoundingMode.HALF_UP).doubleValue());
            }
        }
        return vo;
    }

    /**
     * AD-04 修复：批量构建 VO（一次查询 category + sku，消除 N+1）。
     * 供管理员商品列表等场景使用。
     */
    public java.util.List<ProductVO> toVOList(java.util.List<Product> products) {
        if (products == null || products.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        java.util.Set<Long> categoryIds = products.stream()
                .map(Product::getCategoryId)
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        Map<Long, String> categoryNameMap = new java.util.HashMap<>();
        if (!categoryIds.isEmpty()) {
            categoryMapper.selectBatchIds(categoryIds)
                    .forEach(c -> categoryNameMap.put(c.getId(), c.getName()));
        }
        java.util.Set<Long> productIds = products.stream()
                .map(Product::getId)
                .collect(java.util.stream.Collectors.toSet());
        Map<Long, List<com.pzhu.mall.modules.product.entity.Sku>> skuMap = new java.util.HashMap<>();
        if (!productIds.isEmpty()) {
            var skuQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.product.entity.Sku>();
            skuQw.in(com.pzhu.mall.modules.product.entity.Sku::getProductId, productIds)
                    .eq(com.pzhu.mall.modules.product.entity.Sku::getIsDeleted, 0);
            skuMapper.selectList(skuQw).forEach(sku ->
                    skuMap.computeIfAbsent(sku.getProductId(), k -> new java.util.ArrayList<>()).add(sku));
        }
        return products.stream()
                .map(p -> toVO(p, categoryNameMap.get(p.getCategoryId()), skuMap.getOrDefault(p.getId(), null)))
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * FRONT-QA-02 修复：批量填充商品真实评分（review 表按商品聚合，无评价置 null）。
     */
    private void fillRating(List<ProductVO> voList) {
        if (voList == null || voList.isEmpty()) {
            return;
        }
        java.util.Set<Long> productIds = voList.stream()
                .map(ProductVO::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (productIds.isEmpty()) {
            return;
        }
        List<java.util.Map<String, Object>> rows = reviewMapper.selectAvgRatingByProductIds(new ArrayList<>(productIds));
        if (rows == null || rows.isEmpty()) {
            return;
        }
        java.util.Map<Long, Double> ratingMap = new java.util.HashMap<>();
        for (java.util.Map<String, Object> row : rows) {
            Object pid = row.get("productId");
            Object avg = row.get("avgRating");
            if (pid instanceof Number && avg instanceof Number) {
                ratingMap.put(((Number) pid).longValue(), ((Number) avg).doubleValue());
            }
        }
        voList.forEach(vo -> {
            if (vo.getId() != null) {
                Double avg = ratingMap.get(vo.getId());
                // 第8批 P2：列表评分与详情页统一保留 1 位小数（HALF_UP）
                vo.setRating(avg == null ? null
                        : java.math.BigDecimal.valueOf(avg).setScale(1, java.math.RoundingMode.HALF_UP).doubleValue());
            }
        });
    }

    /**
     * m3 修复：批量构建 VO，使用预加载的 categoryName 和 skuList，消除 N+1 查询。
     */
    ProductVO toVO(Product product, String preloadedCategoryName,
                   List<com.pzhu.mall.modules.product.entity.Sku> preloadedSkus) {
        ProductVO vo = new ProductVO();
        vo.setId(product.getId());
        vo.setShopId(product.getShopId());
        vo.setCategoryId(product.getCategoryId());
        vo.setName(product.getName());
        vo.setMainImage(product.getMainImage());
        vo.setImages(product.getImages());
        vo.setDetail(product.getDetail());
        vo.setPrice(product.getPrice());
        vo.setOriginalPrice(product.getOriginalPrice());
        vo.setStock(product.getStock());
        vo.setSales(product.getSales());
        vo.setStatus(product.getStatus());
        vo.setCreateTime(product.getCreateTime());

        // 使用预加载的 category 名称（若未预加载则回退单独查询）
        if (preloadedCategoryName != null) {
            vo.setCategoryName(preloadedCategoryName);
        } else {
            Category category = categoryMapper.selectById(product.getCategoryId());
            if (category != null) {
                vo.setCategoryName(category.getName());
            }
        }

        // 使用预加载的 SKU 列表（若未预加载则回退单独查询）
        List<com.pzhu.mall.modules.product.entity.Sku> skus = preloadedSkus;
        if (skus == null) {
            var skuQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.product.entity.Sku>();
            skuQw.eq(com.pzhu.mall.modules.product.entity.Sku::getProductId, product.getId())
                 .eq(com.pzhu.mall.modules.product.entity.Sku::getIsDeleted, 0);
            skus = skuMapper.selectList(skuQw);
        }
        if (skus != null) {
            vo.setSkuList(skus.stream().map(sku -> {
                SkuVO sv = new SkuVO();
                sv.setId(sku.getId());
                sv.setProductId(sku.getProductId());
                sv.setSpecJson(sku.getSpecJson());
                sv.setPrice(sku.getPrice());
                sv.setStock(sku.getStock());
                sv.setImage(sku.getImage());
                return sv;
            }).collect(java.util.stream.Collectors.toList()));
        }

        return vo;
    }

    private void recordSearchHistory(String keyword) {
        try {
            // 安全修复：匿名搜索不落库（此前以 userId=0 无限写入 search_history 刷库）
            Long currentUserId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
            if (currentUserId == null) {
                return;
            }
            var history = new com.pzhu.mall.modules.statistics.entity.SearchHistory();
            history.setUserId(currentUserId);
            history.setKeyword(keyword.length() > 100 ? keyword.substring(0, 100) : keyword);
            searchHistoryMapper.insert(history);
        } catch (Exception e) {
            log.warn("记录搜索历史失败, keyword={}", keyword, e);
        }
    }

    // ==================== D-3 搜索历史 ====================

    /**
     * 查询当前用户最近搜索关键词（去重，最多 limit 条）。
     * 未登录返回空列表。
     */
    public List<String> listSearchHistory(Long userId, int limit) {
        if (userId == null) {
            return List.of();
        }
        List<com.pzhu.mall.modules.statistics.entity.SearchHistory> list = searchHistoryMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.statistics.entity.SearchHistory>()
                        .eq(com.pzhu.mall.modules.statistics.entity.SearchHistory::getUserId, userId)
                        .orderByDesc(com.pzhu.mall.modules.statistics.entity.SearchHistory::getCreateTime)
                        .last("LIMIT " + Math.min(Math.max(limit, 1), 50)));
        return list.stream()
                .map(com.pzhu.mall.modules.statistics.entity.SearchHistory::getKeyword)
                .filter(k -> k != null && !k.isBlank())
                .distinct()
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * 清空当前用户搜索历史。
     */
    public void clearSearchHistory(Long userId) {
        if (userId == null) {
            return;
        }
        searchHistoryMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.statistics.entity.SearchHistory>()
                .eq(com.pzhu.mall.modules.statistics.entity.SearchHistory::getUserId, userId));
    }

    // ==================== R-3 商品浏览历史 ====================

    /**
     * 查询当前用户最近浏览的商品（去重，最多 limit 条）。
     * <p>数据源 user_behavior type=1；过滤下架/已删；按浏览时间倒序。
     * 未登录返回空列表。</p>
     */
    public List<ProductVO> listBrowseHistory(Long userId, int limit) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = Math.min(Math.max(limit, 1), 50);
        List<com.pzhu.mall.modules.behavior.entity.UserBehavior> recent = userBehaviorMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.behavior.entity.UserBehavior>()
                        .eq(com.pzhu.mall.modules.behavior.entity.UserBehavior::getUserId, userId)
                        .eq(com.pzhu.mall.modules.behavior.entity.UserBehavior::getBehaviorType, 1)
                        .orderByDesc(com.pzhu.mall.modules.behavior.entity.UserBehavior::getCreateTime)
                        .last("LIMIT " + Math.min(safeLimit * 5, 100)));
        if (recent.isEmpty()) {
            return List.of();
        }
        // 按商品去重（保留最近浏览顺序）
        LinkedHashSet<Long> productIds = new LinkedHashSet<>();
        for (var b : recent) {
            if (b.getProductId() != null) {
                productIds.add(b.getProductId());
                if (productIds.size() >= safeLimit) {
                    break;
                }
            }
        }
        if (productIds.isEmpty()) {
            return List.of();
        }
        List<Product> products = productMapper.selectBatchIds(productIds);
        // 过滤下架/已删，保持浏览顺序
        Map<Long, Product> onlineMap = products.stream()
                .filter(p -> Integer.valueOf(1).equals(p.getStatus()) && Integer.valueOf(0).equals(p.getIsDeleted()))
                .collect(java.util.stream.Collectors.toMap(Product::getId, p -> p));
        List<Product> ordered = productIds.stream().map(onlineMap::get).filter(java.util.Objects::nonNull).toList();
        return toVOList(ordered);
    }
}
