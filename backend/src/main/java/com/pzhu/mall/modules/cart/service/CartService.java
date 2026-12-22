package com.pzhu.mall.modules.cart.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.enums.ProductStatus;
import com.pzhu.mall.modules.cart.entity.Cart;
import com.pzhu.mall.modules.cart.mapper.CartMapper;
import com.pzhu.mall.modules.cart.vo.CartVO;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 购物车服务。
 */
@Service
public class CartService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CartService.class);

    @Resource
    private CartMapper cartMapper;

    @Resource
    private ProductMapper productMapper;

    @Resource
    private SkuMapper skuMapper;

    // FRONT-06 修复：填充购物车项店铺信息（shopId/shopName），供确认页跨店拆单
    @Resource
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;

    /** #23：分类禁用/删除时购物车行标记失效 */
    @Resource
    private com.pzhu.mall.modules.product.mapper.CategoryMapper categoryMapper;

    /** #17：加购成功记录行为 type=5，供转化漏斗统计（测试环境可为 null） */
    @Resource
    private com.pzhu.mall.modules.behavior.service.BehaviorService behaviorService;

    /** M-02：单条购物车项的最大购买数量上限 */
    private static final int MAX_CART_QUANTITY = 99;

    /**
     * 获取当前用户的购物车列表（含商品信息）。
     */
    public List<CartVO> listVO() {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        LambdaQueryWrapper<Cart> qw = new LambdaQueryWrapper<>();
        qw.eq(Cart::getUserId, userId).orderByDesc(Cart::getCreateTime);
        List<Cart> items = cartMapper.selectList(qw);

        if (items.isEmpty()) {
            return java.util.Collections.emptyList();
        }

            // 批量加载所有商品和 SKU（消除 N+1 查询）
            Set<Long> productIds = items.stream()
                    .map(Cart::getProductId)
                    .collect(Collectors.toSet());
            List<Product> products = productMapper.selectBatchIdsIncludeDeleted(productIds);
            if (products == null) {
                products = java.util.Collections.emptyList();
            }
            Map<Long, Product> productMap = products.stream()
                    .collect(Collectors.toMap(Product::getId, p -> p));

            Set<Long> skuIds = items.stream()
                    .map(Cart::getSkuId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            Map<Long, Sku> skuMap = new HashMap<>();
            if (!skuIds.isEmpty()) {
                List<Sku> skuList = skuMapper.selectBatchIds(skuIds);
                skuMap = skuList.stream()
                        .collect(Collectors.toMap(Sku::getId, s -> s));
            }

            // FRONT-06 修复：批量加载店铺信息（shopName），避免 N+1
            Set<Long> shopIds = products.stream()
                    .map(Product::getShopId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            Map<Long, String> shopNameMap = new HashMap<>();
            Map<Long, Integer> shopStatusMap = new HashMap<>();
            Set<Long> missingShopIds = new HashSet<>();
            if (!shopIds.isEmpty()) {
                List<com.pzhu.mall.modules.shop.entity.Shop> shops = shopMapper.selectBatchIds(shopIds);
                if (shops != null) {
                    Set<Long> foundShopIds = new HashSet<>();
                    for (com.pzhu.mall.modules.shop.entity.Shop s : shops) {
                        foundShopIds.add(s.getId());
                        shopNameMap.put(s.getId(), s.getName());
                        boolean shopValid = (s.getIsDeleted() == null || s.getIsDeleted() == 0)
                                && Integer.valueOf(1).equals(s.getStatus());
                        shopStatusMap.put(s.getId(), shopValid ? 1 : 0);
                    }
                    for (Long sid : shopIds) {
                        if (!foundShopIds.contains(sid)) {
                            missingShopIds.add(sid);
                        }
                    }
                }
            }

            // #23/#32：批量加载商品分类及父级链，自身或任一父级禁用/删除时购物车行标记失效
            Set<Long> categoryIds = products.stream()
                    .map(Product::getCategoryId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            Map<Long, com.pzhu.mall.modules.product.entity.Category> categoryMap = loadCategoryChain(categoryIds);

        List<CartVO> voList = new ArrayList<>();
        for (Cart item : items) {
            CartVO vo = new CartVO();
            vo.setId(item.getId());
            vo.setProductId(item.getProductId());
            vo.setSkuId(item.getSkuId());
            vo.setQuantity(item.getQuantity());
            vo.setSelected(item.getSelected());

            Product product = productMap.get(item.getProductId());
            // #23：已删除商品不再静默丢弃，返回失效行供用户删除
            if (product == null) {
                vo.setProductName("商品已失效");
                vo.setMainImage("");
                vo.setPrice(BigDecimal.ZERO);
                vo.setStock(0);
                vo.setStockEnough(false);
                vo.setAvailable(false);
                vo.setAvailableReason("商品已失效");
                vo.setSelected(0);
                voList.add(vo);
                continue;
            }
            vo.setProductName(product.getName());
            vo.setMainImage(product.getMainImage());
            vo.setPrice(product.getPrice());
            vo.setStock(product.getStock());
            vo.setProductStatus(product.getStatus());
            // FRONT-06 修复：填充店铺信息（商品下架时 productMap 缺失会 continue，此处仅当 product 存在时设置）
            vo.setShopId(product.getShopId());
            vo.setShopName(shopNameMap.get(product.getShopId()));
            vo.setShopStatus(shopStatusMap.get(product.getShopId()));

            // #23：可用性综合判定（已删/下架/店铺冻结/规格失效）
            boolean available = true;
            String reason = null;
            if (product.getIsDeleted() != null && product.getIsDeleted() == 1) {
                available = false;
                reason = "商品已失效";
            } else if (ProductStatus.of(product.getStatus()) != ProductStatus.ONLINE) {
                available = false;
                reason = "商品已下架";
            } else if (product.getShopId() != null && missingShopIds.contains(product.getShopId())) {
                available = false;
                reason = "店铺已失效";
            } else if (product.getShopId() != null && shopStatusMap.containsKey(product.getShopId())) {
                Integer shopStatus = shopStatusMap.get(product.getShopId());
                if (shopStatus == null || shopStatus != 1) {
                    available = false;
                    reason = "店铺已冻结或停业";
                }
            }
            if (available && product.getCategoryId() != null && categoryMapper != null) {
                if (!isCategoryChainEnabled(product.getCategoryId(), categoryMap)) {
                    available = false;
                    reason = "商品分类已下架";
                }
            }

            if (item.getSkuId() != null) {
                Sku sku = skuMap.get(item.getSkuId());
                if (sku != null) {
                    vo.setSpecText(sku.getSpecJson());
                    vo.setPrice(sku.getPrice());
                    vo.setStock(sku.getStock());
                    vo.setStockEnough(sku.getStock() != null && sku.getStock() >= item.getQuantity());
                } else {
                    // 引用已失效的 SKU（商品编辑后软删重建）：标记失效，前端友好提示
                    vo.setStockEnough(false);
                    available = false;
                    reason = "商品规格已失效";
                }
            } else {
                // CR-04 修复：无 SKU 商品同样设置 stockEnough（此前为 null，前端可能误判库存）
                vo.setStockEnough(product.getStock() != null && product.getStock() >= item.getQuantity());
            }
            vo.setAvailable(available);
            vo.setAvailableReason(reason);
            // #23：失效行或库存不足行不参与结算：返回选中态 0，前端勾选框同步禁用
            if (!available || !Boolean.TRUE.equals(vo.getStockEnough())) {
                vo.setSelected(0);
            }
            voList.add(vo);
        }
        return voList;
    }

    /** #32：批量加载分类及其全部祖先分类（防环，缺失父级跳过）。 */
    private Map<Long, com.pzhu.mall.modules.product.entity.Category> loadCategoryChain(Set<Long> categoryIds) {
        Map<Long, com.pzhu.mall.modules.product.entity.Category> map = new HashMap<>();
        if (categoryMapper == null || categoryIds == null || categoryIds.isEmpty()) {
            return map;
        }
        Set<Long> pending = new HashSet<>(categoryIds);
        while (!pending.isEmpty()) {
            List<com.pzhu.mall.modules.product.entity.Category> batch = categoryMapper.selectBatchIds(pending);
            pending = new HashSet<>();
            if (batch == null) {
                break;
            }
            for (com.pzhu.mall.modules.product.entity.Category c : batch) {
                if (c == null || c.getId() == null) {
                    continue;
                }
                map.putIfAbsent(c.getId(), c);
                Long parentId = c.getParentId();
                if (parentId != null && parentId != 0L && !map.containsKey(parentId)) {
                    pending.add(parentId);
                }
            }
        }
        return map;
    }

    /** #32：分类自身及所有父级均未删除且启用；直属分类缺失视为失效。 */
    private boolean isCategoryChainEnabled(Long categoryId,
            Map<Long, com.pzhu.mall.modules.product.entity.Category> categoryMap) {
        Set<Long> visited = new HashSet<>();
        Long cursor = categoryId;
        boolean direct = true;
        while (cursor != null && cursor != 0L && visited.add(cursor)) {
            com.pzhu.mall.modules.product.entity.Category category = categoryMap.get(cursor);
            if (category == null) {
                return !direct;
            }
            direct = false;
            if ((category.getIsDeleted() != null && category.getIsDeleted() == 1)
                    || !Integer.valueOf(1).equals(category.getStatus())) {
                return false;
            }
            cursor = category.getParentId();
        }
        return true;
    }

    /**
     * 添加到购物车（已存在时原子累加数量）。
     */
    public void add(Cart cart) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        cart.setUserId(userId);
        cart.setId(null); // 防止请求体携带主键造成误更新
        // 校验数量必须为正数
        if (cart.getQuantity() == null || cart.getQuantity() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品数量必须大于0");
        }

        // M-02 修复：加购时校验商品状态、规格与库存
        Product product = productMapper.selectById(cart.getProductId());
        if (product == null || (product.getIsDeleted() != null && product.getIsDeleted() == 1)) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
        }
        if (ProductStatus.of(product.getStatus()) != ProductStatus.ONLINE) {
            throw new BusinessException(ErrorCode.PRODUCT_OFFLINE_ORDER);
        }
        // #32：加购同样校验分类自身及父级链，禁用/已删除分类下商品禁止加购
        if (product.getCategoryId() != null && categoryMapper != null
                && !isCategoryChainEnabled(product.getCategoryId(),
                        loadCategoryChain(Collections.singleton(product.getCategoryId())))) {
            throw new BusinessException(ErrorCode.PRODUCT_OFFLINE_ORDER, "该商品所属分类已停用");
        }
        int stock;
        if (cart.getSkuId() != null) {
            Sku sku = skuMapper.selectById(cart.getSkuId());
            if (sku == null) {
                throw new BusinessException(ErrorCode.SKU_NOT_FOUND);
            }
            // C-1 修复：校验 SKU 与商品的绑定关系，防止用其他商品的低价 SKU 加购本商品（价格篡改）
            if (!cart.getProductId().equals(sku.getProductId())) {
                throw new BusinessException(ErrorCode.SKU_PRODUCT_MISMATCH);
            }
            stock = sku.getStock() != null ? sku.getStock() : 0;
        } else {
            stock = product.getStock() != null ? product.getStock() : 0;
        }
        if (cart.getQuantity() > MAX_CART_QUANTITY) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单件商品加购数量不能超过 " + MAX_CART_QUANTITY);
        }
        if (cart.getQuantity() > stock) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH);
        }
        // 第10批 P0：累加条件同时受购物车上限与当前库存约束
        int maxAllowed = Math.min(MAX_CART_QUANTITY, Math.max(0, stock));

        // 审计修复（P1-7）：多规格商品必须先选择规格。
        // 原实现允许 skuId=null 直接按商品库存加购，多规格商品会绕过 SKU 库存与价格，
        // 下单时按 SKU 扣减失败或价格被篡改。
        if (cart.getSkuId() == null) {
            Long skuCount = skuMapper.selectCount(new LambdaQueryWrapper<Sku>()
                    .eq(Sku::getProductId, cart.getProductId())
                    .eq(Sku::getIsDeleted, 0));
            if (skuCount != null && skuCount > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "请先选择商品规格");
            }
        }

        // 审计修复（P1-7）：合并已有行前显式校验累加后的数量。
        // 原实现直接 incrementQuantity()，超限（>99 或 >库存）时 UPDATE 影响 0 行，
        // 会跌入 insert 分支：SKU 商品撞唯一键后被 catch 静默吞掉（加购"成功"但数量没变），
        // 非 SKU 商品则可能插入出重复行。
        List<Cart> existingRows = cartMapper.selectList(existingRowQuery(userId, cart.getProductId(), cart.getSkuId()));
        if (existingRows != null && !existingRows.isEmpty()) {
            mergeIntoExistingRows(existingRows, cart.getQuantity(), stock, maxAllowed);
            recordCartAddBehavior(userId, cart.getProductId());
            return;
        }

        // 无已有行：新增（并发下唯一键冲突则回退为原子累加）。
        // F-03 修复：cart.sku_id_key 生成列唯一键使无 SKU 商品的并发插入同样撞键，
        // 此前 sku_id=NULL 永不撞键，两请求会各插入一行形成重复行。
        cart.setSelected(1);
        cart.setCreateTime(LocalDateTime.now());
        try {
            cartMapper.insert(cart);
        } catch (DuplicateKeyException e) {
            List<Cart> rows = cartMapper.selectList(existingRowQuery(userId, cart.getProductId(), cart.getSkuId()));
            if (rows == null || rows.isEmpty()) {
                throw incrementConflictException(stock);
            }
            mergeIntoExistingRows(rows, cart.getQuantity(), stock, maxAllowed);
        }
        recordCartAddBehavior(userId, cart.getProductId());
    }

    /** #17：加购行为埋点 best-effort，失败不影响加购主流程。 */
    private void recordCartAddBehavior(Long userId, Long productId) {
        if (behaviorService == null || userId == null || productId == null) return;
        try {
            behaviorService.record(userId, productId, 5);
        } catch (Exception e) {
            log.warn("[购物车] 加购行为埋点失败 userId={} productId={}", userId, productId, e);
        }
    }

    /**
     * 把本次加购数量合并进已有购物车行（F-03 修复）。
     * <p>多行（历史重复行，V7 迁移前产生）时按总量校验，保留最小 id 的行并把数量
     * 置为合并总量，其余行删除；单行时按行 id 原子累加——此前按 user+product+sku
     * 条件更新会同时累加所有重复行，合计可突破上限与库存。</p>
     */
    private void mergeIntoExistingRows(List<Cart> existingRows, int addedQty, int stock, int maxAllowed) {
        Cart exist = existingRows.get(0);
        int existingQty = 0;
        for (Cart row : existingRows) {
            existingQty += row.getQuantity() != null ? row.getQuantity() : 0;
        }
        if (existingQty + addedQty > MAX_CART_QUANTITY) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "购物车中该商品数量已达上限 " + MAX_CART_QUANTITY + "（已有 " + existingQty + " 件）");
        }
        if (existingQty + addedQty > stock) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH);
        }
        if (existingRows.size() > 1) {
            log.warn("[购物车] 商品={} SKU={} 存在 {} 条重复行，合并为一行（保留 id={}）",
                    exist.getProductId(), exist.getSkuId(), existingRows.size(), exist.getId());
            cartMapper.update(null, new LambdaUpdateWrapper<Cart>()
                    .set(Cart::getQuantity, existingQty + addedQty)
                    .eq(Cart::getId, exist.getId()));
            for (int i = 1; i < existingRows.size(); i++) {
                cartMapper.deleteById(existingRows.get(i).getId());
            }
            return;
        }
        int updated = incrementQuantity(exist.getId(), addedQty, maxAllowed);
        if (updated == 0) {
            // 并发累加后超库存/超上限：按真实原因显式报错，不再跌入 insert 产生重复行
            throw incrementConflictException(stock);
        }
    }

    /**
     * 构造"用户 + 商品 + SKU"的已有行查询条件（skuId 为空时用 IS NULL 匹配，
     * 按 id 升序保证合并时保留最早的行）。
     */
    private LambdaQueryWrapper<Cart> existingRowQuery(Long userId, Long productId, Long skuId) {
        LambdaQueryWrapper<Cart> qw = new LambdaQueryWrapper<Cart>()
                .eq(Cart::getUserId, userId)
                .eq(Cart::getProductId, productId);
        if (skuId == null) {
            qw.isNull(Cart::getSkuId);
        } else {
            qw.eq(Cart::getSkuId, skuId);
        }
        qw.orderByAsc(Cart::getId);
        return qw;
    }

    /**
     * 对指定购物车行（按行 id）原子累加数量（F-03 修复）。
     * <p>CR-01 修复：setSql 改用参数化占位，消除字符串拼接数值。
     * <p>CR-03 修复：累加条件附加 {@code quantity + n <= maxAllowed}，
     * 并发累加（如两次各加 60）无法超过上限——超限时 UPDATE 影响 0 行返回 0，由调用方处理。</p>
     * <p>按行 id 更新而非 user+product+sku 条件：历史重复行存在时条件更新会同时
     * 累加多行，合计突破 99/库存上限。</p>
     */
    private BusinessException incrementConflictException(int stock) {
        if (stock < MAX_CART_QUANTITY) {
            return new BusinessException(ErrorCode.STOCK_NOT_ENOUGH);
        }
        return new BusinessException(ErrorCode.PARAM_ERROR,
                "购物车中该商品数量已达上限 " + MAX_CART_QUANTITY);
    }

    private int incrementQuantity(Long cartId, int quantity, int maxAllowed) {
        if (quantity <= 0 || maxAllowed < quantity) {
            return 0;
        }
        LambdaUpdateWrapper<Cart> uw = new LambdaUpdateWrapper<Cart>()
                .setSql("quantity = quantity + {0}", quantity)
                .le(Cart::getQuantity, maxAllowed - quantity)
                .eq(Cart::getId, cartId);
        return cartMapper.update(null, uw);
    }

    /**
     * 更新购物车项。
     * <p>CR-02 修复：修改数量时复用加购校验（≤上限、≤库存、商品 ONLINE），
     * 此前仅校验 >0，可将数量改成 9999。</p>
     */
    public void update(Long id, Cart data) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Cart exist = cartMapper.selectById(id);
        if (exist == null || !exist.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // 空更新直接返回：quantity/selected 均为空时不再执行无意义 UPDATE（也避免全 null 实体报错）
        if (data == null || (data.getQuantity() == null && data.getSelected() == null)) {
            return;
        }
        // 第7批 P2-7：selected 仅允许 0/1（null 表示本次不更新选中状态）
        if (data.getSelected() != null && data.getSelected() != 0 && data.getSelected() != 1) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "选中状态不合法");
        }
        // 校验数量必须为正数
        if (data.getQuantity() != null && data.getQuantity() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品数量必须大于0");
        }
        // CR-02 修复：数量修改复用 add 的边界校验
        if (data.getQuantity() != null) {
            if (data.getQuantity() > MAX_CART_QUANTITY) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "单件商品数量不能超过 " + MAX_CART_QUANTITY);
            }
            // 审计修复（P1-6）：商品不存在/已软删/已下架一律禁止修改（原实现 product==null 时跳过校验）
            Product product = productMapper.selectById(exist.getProductId());
            if (product == null || Integer.valueOf(1).equals(product.getIsDeleted())) {
                throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
            }
            if (product.getStatus() == null || ProductStatus.of(product.getStatus()) != ProductStatus.ONLINE) {
                throw new BusinessException(ErrorCode.PRODUCT_OFFLINE_ORDER);
            }
            // 库存校验：SKU 商品查 sku，无 SKU 商品查 product
            int stock;
            if (exist.getSkuId() != null) {
                Sku sku = skuMapper.selectById(exist.getSkuId());
                stock = sku != null && sku.getStock() != null ? sku.getStock() : 0;
            } else {
                stock = product.getStock() != null ? product.getStock() : 0;
            }
            if (data.getQuantity() > stock) {
                throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH);
            }
        }
        // M-03 修复：仅允许更新 quantity/selected，禁止覆写 userId/productId/skuId（Mass Assignment）。
        // updateById 忽略 null 字段，因此新建实体只会写入这两个可变字段。
        Cart update = new Cart();
        update.setId(id);
        update.setQuantity(data.getQuantity());
        update.setSelected(data.getSelected());
        cartMapper.updateById(update);
    }

    /**
     * 删除购物车项。
     */
    public void delete(Long id) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Cart exist = cartMapper.selectById(id);
        if (exist == null || !exist.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        cartMapper.deleteById(id);
    }

    /**
     * D-4 全选/取消全选：批量更新当前用户购物车所有项的选中状态。
     * 校验 selected ∈ {0,1}，非法值按 0 处理（幂等）。
     */
    public void selectAll(Integer selected) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        int val = (selected != null && selected == 1) ? 1 : 0;
        cartMapper.update(null,
                new LambdaUpdateWrapper<Cart>()
                        .set(Cart::getSelected, val)
                        .eq(Cart::getUserId, userId));
        log.info("[购物车] 用户={} 全选/取消={}", userId, val);
    }
}
