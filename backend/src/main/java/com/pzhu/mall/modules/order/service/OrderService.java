package com.pzhu.mall.modules.order.service;

import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.cart.entity.Cart;
import com.pzhu.mall.modules.cart.mapper.CartMapper;
import com.pzhu.mall.modules.behavior.service.BehaviorService;
import com.pzhu.mall.modules.marketing.service.CouponService;
import com.pzhu.mall.modules.order.dto.CreateOrderDTO;
import com.pzhu.mall.modules.order.dto.ProductItemDTO;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.entity.OrderItem;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.PaymentMapper;
import com.pzhu.mall.modules.order.component.OrderNoGenerator;
import com.pzhu.mall.modules.order.component.StockService;
import com.pzhu.mall.modules.order.vo.OrderItemVO;
import com.pzhu.mall.modules.order.vo.OrderVO;
import com.pzhu.mall.modules.product.service.ReviewService;
import com.pzhu.mall.modules.product.entity.Review;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import com.pzhu.mall.modules.user.entity.Address;
import com.pzhu.mall.modules.user.mapper.AddressMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 订单服务。
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    @Resource
    private OrderNoGenerator orderNoGenerator;

    @Resource
    private StockService stockService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private static final Map<Integer, String> STATUS_MAP = Map.of(
        0, "待付款", 1, "待发货", 2, "已发货",
        4, "已完成", 5, "已取消", 6, "退款中", 7, "已退款"
    );

    /** 幂等 key 过期时间（24 小时，覆盖订单超时取消窗口） */
    private static final long IDEMPOTENT_TTL_HOURS = 24;

    /** 审计修复（P1-13）：分页默认值与上限（pageSize 缺省/非法时回退，避免全表扫描） */
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    @Resource
    private OrderMapper orderMapper;

    @Resource
    private OrderItemMapper orderItemMapper;

    @Resource
    private com.pzhu.mall.modules.order.mapper.RefundMapper refundMapper;

    @Resource
    private PaymentMapper paymentMapper;

    @Resource
    private CartMapper cartMapper;

    @Resource
    private ProductMapper productMapper;

    @Resource
    private SkuMapper skuMapper;

    @Resource
    private ReviewService reviewService;

    @Resource
    private AddressMapper addressMapper;

    @Resource
    private CouponService couponService;

    @Resource
    private com.pzhu.mall.modules.marketing.service.PromotionService promotionService;

    @Resource
    private com.pzhu.mall.modules.marketing.service.PointsService pointsService;

    @Resource
    private BehaviorService behaviorService;

    @Resource
    private com.pzhu.mall.modules.logistics.service.FreightService freightService;

    @Resource
    private com.pzhu.mall.modules.logistics.mapper.LogisticsMapper logisticsMapper;

    @Resource
    private OrderGroupProcessor orderGroupProcessor;

    /** 第11批 P1：冻结店铺商品禁止下单（可选注入，单测未注入时不影响既有用例） */
    @Resource
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;

    /**
     * 提交订单（核心链路）。
     * <p>
     * 按店铺拆单后每组独立执行，每组通过 {@link OrderGroupProcessor#processGroup} 在独立事务中处理，
     * 单组因库存不足等原因失败时，已成功创建的子订单不回滚（符合设计文档要求）。
     * 每组内部通过 Redis 预扣减 + 失败手动回滚保证一致性。
     * <p>
     * 注意：本方法不标注 {@code @Transactional}，因为：
     * <ul>
     *   <li>Redis 库存预扣减操作不应在数据库事务范围内（违反 §10 "Redis 操作放在事务外"）；</li>
     *   <li>每组已由 {@code OrderGroupProcessor} 在自己的数据库事务中独立执行；</li>
     *   <li>购物车删除等操作不阻塞下单事务。</li>
     * </ul>
     */
    public List<OrderVO> createOrder(CreateOrderDTO dto) {
        return createOrderWithWarnings(dto).getOrders();
    }

    /**
     * #13 F-08：返回成功订单与部分失败店铺明细，供 Controller 在 200 响应 message 中显式提示，
     * 避免拆单部分失败被静默吞掉（响应 data 仍为订单列表，保持既有契约）。
     */
    public CreateOrderResult createOrderWithWarnings(CreateOrderDTO dto) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();

        // 0. 校验幂等请求 ID 存在（O-08 修复：SET NX 写入延后至全部入参校验通过后，
        // 避免校验失败也占用 24h 幂等键导致用户无法重试）
        String requestId = dto.getRequestId();
        if (requestId == null || requestId.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "requestId 不能为空");
        }

        // 1. 获取商品列表
        List<ProductItemDTO> items = dto.getProductItems();
        if (items == null || items.isEmpty()) {
            // 审计修复（P1-8）：cartItemIds 为空时直接拒绝——原实现会把空/ null 列表传给
            // .in(Cart::getId, ...)，拼出 `IN ()` 或 `IN (null)` 触发 SQL 语法错误 500
            List<Long> cartItemIds = dto.getCartItemIds();
            if (cartItemIds == null || cartItemIds.isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要购买的商品");
            }
            // 从购物车读取（校验归属：只读取当前用户的购物车项）
            List<Cart> carts = cartMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Cart>()
                    .in(Cart::getId, cartItemIds)
                    .eq(Cart::getUserId, userId)
            );
            items = carts.stream().map(c -> {
                ProductItemDTO p = new ProductItemDTO();
                p.setProductId(c.getProductId());
                p.setSkuId(c.getSkuId());
                p.setQuantity(c.getQuantity());
                // H-3/M-8 修复：记录来源购物车项 ID，便于按成功分组精确清理
                p.setCartId(c.getId());
                return p;
            }).collect(Collectors.toList());
        }

        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR);
        }

        // 2. 加载商品/店铺信息并按 shopId 分组
        Map<Long, List<ProductItemDTO>> byShop = new LinkedHashMap<>();
        for (ProductItemDTO item : items) {
            Product product = productMapper.selectById(item.getProductId());
            if (product == null || product.getIsDeleted() == 1) {
                throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND);
            }
            if (com.pzhu.mall.common.enums.ProductStatus.of(product.getStatus()) != com.pzhu.mall.common.enums.ProductStatus.ONLINE) {
                throw new BusinessException(ErrorCode.PRODUCT_OFFLINE_ORDER);
            }
            // 第11批 P1：下单链路校验店铺营业状态，防止冻结店铺绕过前端直接下单
            if (shopMapper != null && product.getShopId() != null) {
                var shop = shopMapper.selectById(product.getShopId());
                if (shop != null && (Integer.valueOf(1).equals(shop.getIsDeleted())
                        || (shop.getStatus() != null && shop.getStatus() != 1))) {
                    throw new BusinessException(ErrorCode.PRODUCT_OFFLINE_ORDER);
                }
            }
            // 安全修复：在库存预扣减之前校验数量必须为正数（此前负数量会被 Redis 预扣"放行"并虚增库存）
            if (item.getQuantity() == null || item.getQuantity() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "商品数量必须大于0");
            }
            // C-1 修复：校验 SKU 与商品的绑定关系，防止用其他商品的低价 SKU 下单（价格篡改）；
            // 在库存预扣减之前快速失败，避免非法组合被库存扣减的 try-catch 吞成"库存不足"
            if (item.getSkuId() != null) {
                Sku sku = skuMapper.selectById(item.getSkuId());
                if (sku == null) {
                    throw new BusinessException(ErrorCode.SKU_NOT_FOUND);
                }
                if (!item.getProductId().equals(sku.getProductId())) {
                    throw new BusinessException(ErrorCode.SKU_PRODUCT_MISMATCH);
                }
            } else {
                // 第6批 P1-6：多规格商品（存在有效 SKU）禁止不带 skuId 直接下单，与 CartService.add 口径一致
                Long skuCount = skuMapper.selectCount(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Sku>()
                                .eq(Sku::getProductId, item.getProductId())
                                .eq(Sku::getIsDeleted, 0));
                if (skuCount != null && skuCount > 0) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "请先选择商品规格");
                }
            }
            byShop.computeIfAbsent(product.getShopId(), k -> new ArrayList<>()).add(item);
        }

        // 3. 获取收货地址
        Address address = addressMapper.selectById(dto.getAddressId());
        if (address == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // M-01 修复：校验收货地址归属，防止越权使用他人地址下单；
        // 不满足时统一按"不存在"返回，避免暴露他人地址 ID 是否存在
        if (address.getUserId() == null || !address.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // O-11 修复：地址快照改用 Jackson 序列化（原手拼 JSON 在 receiver/phone 含引号时破坏结构）
        String addressSnapshot;
        try {
            java.util.Map<String, String> addrMap = new LinkedHashMap<>();
            addrMap.put("receiver", address.getReceiver());
            addrMap.put("phone", address.getPhone());
            addrMap.put("province", address.getProvince());
            addrMap.put("city", address.getCity());
            addrMap.put("district", address.getDistrict());
            addrMap.put("detail", address.getDetail());
            addressSnapshot = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(addrMap);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BusinessException(ErrorCode.SYSTEM_BUSY, "地址信息序列化失败");
        }

        // O-08 修复：所有入参校验通过后才写入幂等键（SET NX 24h），
        // 校验失败路径不占用幂等键，用户可立即修正后重试
        String idempotentKey = RedisKeyPrefix.ORDER + ":idempotent:" + userId + ":" + requestId;
        Boolean alreadySet = stringRedisTemplate.opsForValue().setIfAbsent(idempotentKey, "1", IDEMPOTENT_TTL_HOURS, java.util.concurrent.TimeUnit.HOURS);
        if (alreadySet != null && !alreadySet) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "订单已提交，请勿重复操作");
        }

        List<OrderVO> allOrders = new ArrayList<>();
        boolean pointsProcessed = false;
        // H-6 修复：优惠券为单一资源，跨分组仅核销一次（与积分同模式）
        boolean couponProcessed = false;
        List<String> failedShops = new ArrayList<>();

        // F-07 修复：幂等键已写入后，分组处理全程纳入外层兜底——
        // 任一未预料异常导致全失败时删除幂等键允许同 requestId 重试（原实现异常冒泡后
        // 幂等键被锁 24h）；已有成功分组时按部分成功语义返回成功订单，不吞已落库订单。
        try {
            // 4. 按分组创建订单（每组独立事务，单组失败跳过并记录，其余组继续）
            for (Map.Entry<Long, List<ProductItemDTO>> entry : byShop.entrySet()) {
                Long shopId = entry.getKey();
                List<ProductItemDTO> groupItems = entry.getValue();

                List<Long> deductedSkus = new ArrayList<>();
                List<Integer> deductedQtys = new ArrayList<>();
                // H-4 修复：无 SKU 商品（单规格，直接用 product.stock）走商品级库存命名空间，
                // 与 SKU 级扣减分开跟踪，回滚时各自归还
                List<Long> deductedProducts = new ArrayList<>();
                List<Integer> deductedProductQtys = new ArrayList<>();
                boolean stockFailed = false;
                try {
                    // 4.7 库存预扣减（该分组内全部商品，失败则回滚该分组已扣减的库存）
                    for (ProductItemDTO item : groupItems) {
                        Sku sku = item.getSkuId() != null ? skuMapper.selectById(item.getSkuId()) : null;
                        if (sku != null) {
                            boolean ok = stockService.deduct(sku.getId(), item.getQuantity());
                            if (!ok) {
                                stockFailed = true;
                                break;
                            }
                            deductedSkus.add(sku.getId());
                            deductedQtys.add(item.getQuantity());
                        } else {
                            // H-4 修复：单规格商品扣减商品级库存
                            boolean ok = stockService.deductProduct(item.getProductId(), item.getQuantity());
                            if (!ok) {
                                stockFailed = true;
                                break;
                            }
                            deductedProducts.add(item.getProductId());
                            deductedProductQtys.add(item.getQuantity());
                        }
                    }
                } catch (Exception e) {
                    // O-03 修复：记录异常栈，避免库存预扣失败根因不可查
                    log.error("[订单] 库存预扣减异常 shopId={} groupSize={}", shopId, groupItems.size(), e);
                    stockFailed = true;
                }
                if (stockFailed) {
                    // F-07 修复：回滚逐条容错（与 processGroup 异常路径一致）。原实现无 try-catch，
                    // Redis 抖动时某条 rollback 抛异常会中断其余回滚（预扣泄漏）、冒泡为 500，
                    // 且全失败删幂等键逻辑被绕过，用户 24h 内同 requestId 无法重试。
                    for (int i = 0; i < deductedSkus.size(); i++) {
                        try {
                            stockService.rollbackWithCompensation(deductedSkus.get(i), deductedQtys.get(i));
                        } catch (Exception rollbackEx) {
                            log.error("[订单] 库存预扣失败后回滚SKU库存失败 shopId={} skuId={} qty={}",
                                    shopId, deductedSkus.get(i), deductedQtys.get(i), rollbackEx);
                        }
                    }
                    for (int i = 0; i < deductedProducts.size(); i++) {
                        try {
                            stockService.rollbackProductWithCompensation(deductedProducts.get(i), deductedProductQtys.get(i));
                        } catch (Exception rollbackEx) {
                            log.error("[订单] 库存预扣失败后回滚商品库存失败 shopId={} productId={} qty={}",
                                    shopId, deductedProducts.get(i), deductedProductQtys.get(i), rollbackEx);
                        }
                    }
                    failedShops.add("店铺" + shopId + "库存不足");
                    continue;
                }

                // 4.8 调用独立事务方法处理该分组（insert order + orderItems + 积分/优惠券 + 购物车清理）
                boolean applyPoints = !pointsProcessed && Boolean.TRUE.equals(dto.getUsePoints());
                // H-6 修复：优惠券仅在首个成功分组计价并核销，后续分组不再触碰券状态
                boolean applyCoupon = !couponProcessed && dto.getUserCouponId() != null;
                // M-8 修复：仅清理本成功分组来源的购物车项（按 cartId 精确匹配），
                // 失败分组的商品保留在购物车，不再"部分失败删全部"
                List<Long> groupCartIds = groupItems.stream()
                        .map(ProductItemDTO::getCartId)
                        .filter(java.util.Objects::nonNull)
                        .collect(Collectors.toList());
                List<OrderVO> groupOrders;
                try {
                    groupOrders = orderGroupProcessor.processGroup(userId, shopId, groupItems, addressSnapshot, address.getProvince(), dto, applyPoints,
                            applyCoupon, groupCartIds.isEmpty() ? null : groupCartIds);
                } catch (Exception e) {
                    // 事务回滚后，归还 Redis 预扣减的库存（第10批 P1：逐条容错，单条失败不阻断其余回滚）
                    for (int i = 0; i < deductedSkus.size(); i++) {
                        try {
                            stockService.rollbackWithCompensation(deductedSkus.get(i), deductedQtys.get(i));
                        } catch (Exception rollbackEx) {
                            log.error("[订单] 拆单异常回滚SKU库存失败 shopId={} skuId={} qty={}",
                                    shopId, deductedSkus.get(i), deductedQtys.get(i), rollbackEx);
                        }
                    }
                    // H-4 修复：同步归还商品级预扣库存
                    for (int i = 0; i < deductedProducts.size(); i++) {
                        try {
                            stockService.rollbackProductWithCompensation(deductedProducts.get(i), deductedProductQtys.get(i));
                        } catch (Exception rollbackEx) {
                            log.error("[订单] 拆单异常回滚商品库存失败 shopId={} productId={} qty={}",
                                    shopId, deductedProducts.get(i), deductedProductQtys.get(i), rollbackEx);
                        }
                    }
                    // O-03 修复：记录异常栈，避免 processGroup 失败根因不可查（此前仅记"店铺xx下单失败"）
                    log.error("[订单] 分组下单异常 shopId={} groupSize={}", shopId, groupItems.size(), e);
                    // DV-02 动态验证修复：透传业务异常信息（如"商品数量必须大于0"），
                    // 避免全失败时用户只看到笼统的"店铺X下单失败"
                    String reason = (e instanceof BusinessException) ? ((BusinessException) e).getMessage() : "下单失败";
                    failedShops.add("店铺" + shopId + reason);
                    continue;
                }
                allOrders.addAll(groupOrders);

                // 标记积分已处理（仅当该分组实际产生积分抵扣时才置位，避免首店无积分可用却抑制后续分组）
                if (applyPoints && !groupOrders.isEmpty()
                        && groupOrders.get(0).getPointsDeductAmount() != null
                        && groupOrders.get(0).getPointsDeductAmount().compareTo(BigDecimal.ZERO) > 0) {
                    pointsProcessed = true;
                }
                // H-6 修复：标记优惠券已核销（仅第一个成功分组核销一次）
                // 安全修复：仅当订单实际抵扣了优惠券（couponDiscountAmount > 0）才视为已处理，
                // 否则券未被核销，后续分组仍可尝试适用（如品类券/店铺券在后面的分组命中）
                if (applyCoupon && !groupOrders.isEmpty()
                        && groupOrders.get(0).getCouponDiscountAmount() != null
                        && groupOrders.get(0).getCouponDiscountAmount().compareTo(BigDecimal.ZERO) > 0) {
                    couponProcessed = true;
                }
            }

            // 汇总部分失败的提示（C5 修复：部分失败返回成功订单+记录警告，不抛异常隐藏成功订单）
            if (!failedShops.isEmpty()) {
                log.warn("订单部分失败: {}", String.join("；", failedShops));
            }
            // DV-01 动态验证修复：全部分组均失败时必须报错，禁止返回"成功+空订单"。
            // 此前库存不足时 failedShops 累积后 continue，最终 allOrders 为空仍返回 code:0，
            // 前端会把下单失败误判为成功（无订单可支付），严重误导用户。
            if (allOrders.isEmpty() && !failedShops.isEmpty()) {
                // 审计修复（P1-8）：全部分组失败时必须删除 24h 幂等键，否则用户修正后
                // 仍被"订单已提交，请勿重复操作"锁死，无法重试（Redis 键不随 DB 事务回滚）。
                // 删除由外层 catch 兜底统一执行（F-07），此处只抛异常，避免重复删除。
                throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                        "下单失败：" + String.join("；", failedShops));
            }

            return new CreateOrderResult(allOrders, failedShops);
        } catch (RuntimeException e) {
            if (!allOrders.isEmpty()) {
                // 部分分组已成功落库：保留幂等键并返回成功订单（与 C5 部分失败语义一致）
                log.error("[订单] 部分分组成功后下单异常，返回已成功订单 userId={} 成功数={}",
                        userId, allOrders.size(), e);
                if (failedShops.isEmpty()) {
                    failedShops.add("部分店铺下单异常，已保留成功订单");
                }
                return new CreateOrderResult(allOrders, failedShops);
            }
            deleteIdempotentKeyQuietly(idempotentKey);
            if (e instanceof BusinessException) {
                throw (BusinessException) e;
            }
            log.error("[订单] 下单异常 userId={}", userId, e);
            throw new BusinessException(ErrorCode.SYSTEM_BUSY, "下单失败，请稍后重试");
        }
    }

    /**
     * F-07 修复：删除下单幂等键（容错：删除失败仅告警，TTL 到期后自动释放）。
     */
    private void deleteIdempotentKeyQuietly(String idempotentKey) {
        try {
            stringRedisTemplate.delete(idempotentKey);
        } catch (Exception e) {
            log.warn("[订单] 全失败回滚幂等键失败 key={}（TTL 到期后自动释放）", idempotentKey, e);
        }
    }

    /**
     * 获取订单详情。
     */
    public OrderVO getDetail(Long orderId) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Order order = orderMapper.selectById(orderId);
        // 审计修复（P2）：买家已软删的订单视作不存在（与 listByUser 的 is_deleted=0 口径一致）；
        // 商家端对账走 listByMerchant/getMerchantOrderDetail，不受买家软删影响
        if (order == null || !order.getUserId().equals(userId)
                || Integer.valueOf(1).equals(order.getIsDeleted())) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return toVO(order);
    }

    /**
     * 获取当前用户的订单列表。
     * <p>O-07 修复：支持分页（pageNum/pageSize 可选）。</p>
     * <p>FRONT-02 修复：新增 status 过滤（参照 listByMerchant 的 status 实现），
     * 前端订单列表 tab 筛选此前因后端忽略 status 参数而恒显示全部订单。</p>
     * <p>审计修复（P1-13）：分页参数钳制——pageNum&lt;1 归 1、pageSize 超出 [1,100] 归边界；
     * 缺省或非法（pageSize&lt;=0）时回退合法默认值，<b>不再退化为全量 selectList</b>
     * （历史订单多的用户会一次性拉全表，pageSize&lt;=0 更会绕过 MyBatis-Plus 分页插件上限）。</p>
     */
    public List<OrderVO> listByUser(Integer pageNum, Integer pageSize, Integer status) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        var qw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order>()
                .eq(Order::getUserId, userId)
                // B-1 审核修正：过滤已删除订单（deleteOrder 软删后不显示）
                .eq(Order::getIsDeleted, 0);
        if (status != null) {
            qw.eq(Order::getStatus, status);
        }
        qw.orderByDesc(Order::getCreateTime);
        int safePageNum = (pageNum == null || pageNum < 1) ? 1 : pageNum;
        int safePageSize = (pageSize == null || pageSize <= 0)
                ? DEFAULT_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Order> page =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(safePageNum, safePageSize);
        List<Order> orders = orderMapper.selectPage(page, qw).getRecords();
        return toVOList(orders);
    }

    /**
     * 兼容旧调用（无分页参数、无状态过滤）。
     */
    public List<OrderVO> listByUser() {
        return listByUser(null, null, null);
    }

    /**
     * 商家端：获取本店铺的订单列表。
     */
    public List<OrderVO> listByMerchant(Long shopId, Integer status) {
        return listByMerchant(shopId, status, 1, 50);
    }

    public long countByMerchant(Long shopId, Integer status) {
        return orderMapper.countByShopIdIncludeDeleted(shopId, status);
    }

    /** 第8批 P1：商家订单列表分页（默认 50，最大 100），避免全量订单与明细一次性载入内存。 */
    public List<OrderVO> listByMerchant(Long shopId, Integer status, Integer pageNum, Integer pageSize) {
        int safePageNum = (pageNum == null || pageNum < 1) ? 1 : pageNum;
        int safePageSize = (pageSize == null || pageSize <= 0) ? 50 : Math.min(pageSize, 100);
        int offset = (safePageNum - 1) * safePageSize;
        // 第6批 P1-5：商家端对账订单不因买家软删而丢失，使用显式 SQL（不受全局逻辑删除注入影响）
        List<Order> orders = orderMapper.selectByShopIdIncludeDeleted(shopId, status, offset, safePageSize);
        return toVOList(orders);
    }

    /**
     * 商家端：发货（校验订单店铺归属，原子更新防并发）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void ship(Long orderId, String logisticsCompany, String trackingNo, Long shopId) {
        Order order = orderMapper.selectById(orderId);
        if (order == null || !order.getShopId().equals(shopId)) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        // #25 N-11：同目标重复发货幂等（物流公司/单号一致才视为同一操作）
        if (order.getStatus() == 2) {
            if (isSameShipment(orderId, logisticsCompany, trackingNo)) {
                return;
            }
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "订单已发货，物流信息不一致");
        }
        if (order.getStatus() != 1) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }

        // M5 修复：原子更新，WHERE status=1 防重复发货
        boolean updated = orderMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                        .set(Order::getStatus, 2)
                        .eq(Order::getId, orderId)
                        .eq(Order::getStatus, 1)
        ) > 0;
        if (!updated) {
            // 并发复查：若已被同参数请求置为已发货，则幂等成功；否则说明状态被其他操作改变
            Order latest = orderMapper.selectById(orderId);
            if (latest != null && latest.getStatus() == 2
                    && isSameShipment(orderId, logisticsCompany, trackingNo)) {
                return;
            }
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }

        // #18：部分数量退款后发货清单按行剩余数量统计；全部非赠品行已退则无货可发
        java.util.List<com.pzhu.mall.modules.order.entity.Refund> approvedRefunds = loadApprovedRefunds(orderId);
        java.util.List<com.pzhu.mall.modules.order.entity.OrderItem> shipItems = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.OrderItem>()
                        .eq(com.pzhu.mall.modules.order.entity.OrderItem::getOrderId, orderId));
        int refundedQty = 0;
        int remainingQty = 0;
        if (shipItems != null) {
            for (com.pzhu.mall.modules.order.entity.OrderItem item : shipItems) {
                int lineQty = item.getQuantity() != null ? item.getQuantity() : 0;
                if (Integer.valueOf(1).equals(item.getIsGift())) {
                    remainingQty += lineQty;
                    continue;
                }
                int lineRefunded = 0;
                if (item.getId() != null) {
                    for (com.pzhu.mall.modules.order.entity.Refund r : approvedRefunds) {
                        if (!item.getId().equals(r.getOrderItemId())) continue;
                        // 与 RefundService.sumApprovedRefundedQuantity 口径一致：历史空 quantity 按整行数量计
                        int q = (r.getQuantity() != null && r.getQuantity() > 0) ? r.getQuantity() : lineQty;
                        lineRefunded += Math.min(q, lineQty);
                    }
                    lineRefunded = Math.min(lineRefunded, lineQty);
                }
                refundedQty += lineRefunded;
                remainingQty += Math.max(0, lineQty - lineRefunded);
            }
        }
        if (remainingQty <= 0 && refundedQty > 0) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "订单商品已全部退款，无可发货商品");
        }

        // 写入物流记录
        com.pzhu.mall.modules.logistics.entity.Logistics logistics = new com.pzhu.mall.modules.logistics.entity.Logistics();
        logistics.setOrderId(orderId);
        logistics.setCompany(logisticsCompany);
        logistics.setTrackingNo(trackingNo);
        logistics.setStatus(0); // 0-已发货（与 logistics.status 列注释及 LogisticsQueryService 轨迹口径对齐）
        logistics.setLastTrackInfo(refundedQty > 0
                ? "商家已发货，等待快递揽收（已退款 " + refundedQty + " 件不发货）"
                : "商家已发货，等待快递揽收");
        logistics.setCreateTime(java.time.LocalDateTime.now());
        logistics.setUpdateTime(java.time.LocalDateTime.now());
        logisticsMapper.insert(logistics);
    }

    /** #25 N-11：判断订单是否已存在相同物流公司+单号的发货记录。 */
    private boolean isSameShipment(Long orderId, String logisticsCompany, String trackingNo) {
        if (logisticsMapper == null) return false;
        try {
            com.pzhu.mall.modules.logistics.entity.Logistics existing = logisticsMapper.selectOne(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.logistics.entity.Logistics>()
                            .eq(com.pzhu.mall.modules.logistics.entity.Logistics::getOrderId, orderId)
                            .orderByDesc(com.pzhu.mall.modules.logistics.entity.Logistics::getId)
                            .last("LIMIT 1"));
            return existing != null
                    && java.util.Objects.equals(logisticsCompany, existing.getCompany())
                    && java.util.Objects.equals(trackingNo, existing.getTrackingNo());
        } catch (Exception e) {
            log.warn("[订单] 查询发货记录失败 orderId={}", orderId, e);
            return false;
        }
    }

    /** #18：订单已审核通过的退款记录（整单退款无 orderItemId，不参与行数量统计）。 */
    private List<com.pzhu.mall.modules.order.entity.Refund> loadApprovedRefunds(Long orderId) {
        if (refundMapper == null || orderId == null) return java.util.Collections.emptyList();
        List<com.pzhu.mall.modules.order.entity.Refund> refunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.Refund>()
                        .eq(com.pzhu.mall.modules.order.entity.Refund::getOrderId, orderId)
                        .eq(com.pzhu.mall.modules.order.entity.Refund::getStatus, 1));
        return refunds != null ? refunds : java.util.Collections.emptyList();
    }

    /**
     * 商家端：获取指定订单详情（校验店铺归属）。
     */
    public OrderVO getMerchantOrderDetail(Long orderId, Long shopId) {
        // 第6批 P1-5：商家对账不受买家软删影响，走显式 SQL 查询（含 is_deleted=1）
        Order order = orderMapper.selectByIdIncludeDeleted(orderId);
        if (order == null || !order.getShopId().equals(shopId)) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return toVO(order);
    }

    /**
     * 取消订单（用户主动取消）。
     * <p>使用原子 UPDATE（WHERE status=0）防止 TOCTOU 竞态条件，确保并发安全。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void cancelOrder(Long orderId) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();

        // 先读取订单（用于校验归属及后续优惠券/积分处理）
        Order order = orderMapper.selectById(orderId);
        if (order == null || !order.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }

        // #25 N-11：已取消订单重复取消幂等成功；其他非待付款状态由 doCancel 失败后复查再抛错
        if (order.getStatus() != null && order.getStatus() == 5) {
            return;
        }

        boolean updated = doCancel(order);
        if (!updated) {
            Order latest = orderMapper.selectById(orderId);
            if (latest != null && latest.getStatus() != null && latest.getStatus() == 5) {
                return;
            }
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
    }

    /**
     * H-16 修复：系统级取消订单（供超时定时任务调用）。
     * <p>定时任务线程没有登录上下文（LoginUserContext 为 null），不能复用 cancelOrder 的
     * 用户归属校验（equals(null) 恒为 false 会导致超时取消永远失败）。
     * 幂等设计：订单不存在或已不处于"待付款"状态时静默跳过，不抛异常。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void cancelOrderBySystem(Long orderId) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) {
            return;
        }
        doCancel(order);
    }

    /**
     * B-1 删除订单（软删除，任务书"订单管理-删除订单"）。
     *
     * <p>仅已取消(5)/已退款(7) 可删；软删 is_deleted=1 保留流水供对账；
     * 不释放库存/券/积分（已完成或已取消订单资产已结算）。</p>
     * <p>IDOR 防护：仅订单本人可删；原子 UPDATE（WHERE is_deleted=0）防重复删除。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteOrder(Long userId, Long orderId) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) {
            // 兼容逻辑删除配置：已软删订单仍用于判断归属与幂等成功
            try {
                order = orderMapper.selectByIdIncludeDeleted(orderId);
            } catch (Exception e) {
                // 单测或旧 mapper 无该能力时按不存在处理
                log.debug("[订单] 查询已软删订单失败，按不存在处理 orderId={}", orderId, e);
            }
        }
        if (order == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND, "订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            // IDOR 防护：非本人订单
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权操作该订单");
        }
        // #25 N-11：本人已删除订单重复删除幂等成功
        if (Integer.valueOf(1).equals(order.getIsDeleted())) {
            return;
        }
        if (order.getStatus() != 5 && order.getStatus() != 7) {
            // 审核修正：ErrorCode 无 ORDER_STATUS_ERROR，统一 PARAM_ERROR
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仅已取消或已退款的订单可删除");
        }
        boolean updated = orderMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                        .set(Order::getIsDeleted, 1)
                        .eq(Order::getId, orderId)
                        .eq(Order::getIsDeleted, 0)
        ) > 0;
        if (!updated) {
            Order latest = orderMapper.selectById(orderId);
            if (latest == null) {
                try {
                    latest = orderMapper.selectByIdIncludeDeleted(orderId);
                } catch (Exception e) {
                    log.debug("[订单] 查询含已删订单失败 orderId={}", orderId, e);
                }
            }
            if (latest != null && Integer.valueOf(1).equals(latest.getIsDeleted())) {
                return;
            }
            throw new BusinessException(ErrorCode.PARAM_ERROR, "订单状态已变化，请刷新后重试");
        }
        log.info("[订单] 用户={} 删除订单={}", userId, orderId);
    }

    /**
     * 取消订单公共逻辑：原子状态更新 + 库存归还 + 优惠券释放 + 积分扣回。
     *
     * @return true 取消成功；false 订单已不处于待付款状态（被并发处理），调用方自行决定语义
     */
    private boolean doCancel(Order order) {
        Long orderId = order.getId();

        // 原子更新：只在 status=0（待付款）时更新为 status=5（已取消）
        boolean updated = orderMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                        .set(Order::getStatus, 5)
                        .eq(Order::getId, orderId)
                        .eq(Order::getStatus, 0)
        ) > 0;

        if (!updated) {
            return false;
        }

        // 库存归还（L2-02 修复：Redis 归还移至事务提交后执行，避免事务回滚时
        // Redis 库存已归还而 DB 订单未取消，造成可售库存虚增；与支付幂等标记的 afterCommit 模式一致）
        var itemQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.OrderItem>();
        itemQw.eq(com.pzhu.mall.modules.order.entity.OrderItem::getOrderId, orderId);
        List<com.pzhu.mall.modules.order.entity.OrderItem> items = orderItemMapper.selectList(itemQw);
        List<Object[]> skuRollbacks = new ArrayList<>();
        List<Object[]> productRollbacks = new ArrayList<>();
        for (com.pzhu.mall.modules.order.entity.OrderItem item : items) {
            if (item.getSkuId() != null) {
                skuRollbacks.add(new Object[]{item.getSkuId(), item.getQuantity()});
            } else {
                // H-4 修复：单规格商品归还商品级库存
                productRollbacks.add(new Object[]{item.getProductId(), item.getQuantity()});
            }
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && (!skuRollbacks.isEmpty() || !productRollbacks.isEmpty())) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    // F-04 修复：归还失败落补偿记录由定时任务重试，不再仅靠人工对账日志
                    for (Object[] r : skuRollbacks) {
                        stockService.rollbackWithCompensation((Long) r[0], (Integer) r[1]);
                    }
                    for (Object[] r : productRollbacks) {
                        stockService.rollbackProductWithCompensation((Long) r[0], (Integer) r[1]);
                    }
                }
            });
        } else {
            // 无活动事务（防御分支，正常不会走到）：直接归还（失败同样落补偿记录）
            for (Object[] r : skuRollbacks) {
                stockService.rollbackWithCompensation((Long) r[0], (Integer) r[1]);
            }
            for (Object[] r : productRollbacks) {
                stockService.rollbackProductWithCompensation((Long) r[0], (Integer) r[1]);
            }
        }

        // 释放优惠券（检查 couponDiscountAmount 而非 discountAmount，后者包含促销折扣和积分抵扣）
        if (order.getCouponDiscountAmount() != null && order.getCouponDiscountAmount().compareTo(BigDecimal.ZERO) > 0) {
            couponService.releaseByOrderId(orderId);
        }

        // H-5 修复：未支付订单取消时返还下单抵扣的积分（type=2）。
        // 原实现调用 clawback（仅处理 type=1 获取记录），未支付订单无获取记录，抵扣积分永久丢失
        if (order.getPointsDeductAmount() != null && order.getPointsDeductAmount().compareTo(BigDecimal.ZERO) > 0) {
            pointsService.refundDeduct(orderId);
        }
        return true;
    }

    /**
     * 确认收货（原子更新，仅允许从"已发货"状态确认）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void confirmReceive(Long orderId) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Order order = orderMapper.selectById(orderId);
        if (order == null || !order.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        // #25 N-11：已收货订单重复确认幂等成功
        if (order.getStatus() != null && order.getStatus() == 4) {
            return;
        }
        if (order.getStatus() != 2) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }

        // M6 修复：原子更新，WHERE status=2 防止跳过中间状态（红线：2 -> 4）
        // #30 #8：同步写入 complete_time，供售后 15 天时效判定与订单详情展示
        boolean updated = orderMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                        .set(Order::getStatus, 4)
                        .set(Order::getCompleteTime, LocalDateTime.now())
                        .eq(Order::getId, orderId)
                        .eq(Order::getStatus, 2)
        ) > 0;
        if (!updated) {
            Order latest = orderMapper.selectById(orderId);
            if (latest != null && latest.getStatus() != null && latest.getStatus() == 4) {
                return;
            }
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        // #18：确认收货同事务回写物流状态=2（已签收）
        markLogisticsSigned(orderId);
    }

    /** #18：系统自动确认收货（物流签收超时，状态 2 -> 4），幂等静默。 */
    @Transactional(rollbackFor = Exception.class)
    public void autoConfirmReceiveBySystem(Long orderId) {
        Order order = orderMapper.selectById(orderId);
        if (order == null || order.getStatus() == null || order.getStatus() != 2) {
            return;
        }
        boolean updated = orderMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                        .set(Order::getStatus, 4)
                        .set(Order::getCompleteTime, LocalDateTime.now())
                        .eq(Order::getId, orderId)
                        .eq(Order::getStatus, 2)
        ) > 0;
        if (updated) {
            markLogisticsSigned(orderId);
        }
    }

    /** #18：物流状态机 0已发货 -> 2已签收（并更新轨迹文案）。 */
    private void markLogisticsSigned(Long orderId) {
        if (logisticsMapper == null || orderId == null) return;
        // 使用字符串列 UpdateWrapper，避免非 MyBatis 运行环境（单元测试 mock）缺少 Lambda 缓存
        logisticsMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<com.pzhu.mall.modules.logistics.entity.Logistics>()
                        .set("status", 2)
                        .set("last_track_info", "已签收")
                        .set("update_time", LocalDateTime.now())
                        .eq("order_id", orderId));
    }

    /**
     * 支付订单（模拟）。
     */
    @Transactional(rollbackFor = Exception.class)
    public String pay(Long orderId, Integer payType) {
        // O-15 修复：payType 仅支持 1（余额）/2（模拟支付宝）
        if (payType == null || (payType != 1 && payType != 2)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "支付方式仅支持 1=余额/2=模拟支付宝");
        }
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Order order = orderMapper.selectById(orderId);
        // M-15 修复：校验订单归属，防止越权支付他人订单
        if (order == null || !order.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (order.getStatus() != 0) {
            // #25 N-11：已达"已支付"目标状态时重复支付幂等成功，返回原支付流水号；
            // 已取消(5)/已退款(7) 属于不可支付状态，统一返回状态错误。
            if (isPaidStatus(order.getStatus())) {
                return findExistingPayNo(order);
            }
            if (order.getStatus() == 5 || order.getStatus() == 7) {
                throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "订单已取消或已退款，无法支付");
            }
            throw new BusinessException(ErrorCode.ORDER_ALREADY_PAID);
        }

        // 幂等快速失败：事务内检查 Redis 是否已标记已支付（C4 修复：Redis 不可用时降级放行）
        String payKey = RedisKeyPrefix.ORDER + ":paid:" + orderId;
        Boolean alreadyPaid;
        try {
            alreadyPaid = stringRedisTemplate.hasKey(payKey);
        } catch (Exception e) {
            log.warn("Redis unavailable during payment idempotency check, proceeding with DB guard", e);
            alreadyPaid = false;
        }
        if (Boolean.TRUE.equals(alreadyPaid)) {
            // 并发/补单场景：若 DB 已落已支付状态则幂等返回原流水，否则按重复支付拦截
            Order latest = orderMapper.selectById(orderId);
            if (latest != null && isPaidStatus(latest.getStatus())) {
                return findExistingPayNo(latest);
            }
            throw new BusinessException(ErrorCode.ORDER_ALREADY_PAID, "订单已支付，请勿重复支付");
        }

        // 原子更新订单状态（C2 修复：WHERE status=0 防 pay/cancel 竞态）
        boolean updated = orderMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                        .set(Order::getStatus, 1)
                        .set(Order::getPayType, payType)
                        .set(Order::getPayTime, LocalDateTime.now())
                        .eq(Order::getId, orderId)
                        .eq(Order::getStatus, 0)
        ) > 0;
        if (!updated) {
            // #25 N-11：CAS 竞争失败时复查最新状态，若已被并发支付则幂等返回原支付流水
            Order latest = orderMapper.selectById(orderId);
            if (latest != null && isPaidStatus(latest.getStatus())) {
                return findExistingPayNo(latest);
            }
            if (latest != null && (latest.getStatus() == 5 || latest.getStatus() == 7)) {
                throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "订单已取消或已退款，无法支付");
            }
            throw new BusinessException(ErrorCode.ORDER_ALREADY_PAID, "订单已支付，请勿重复支付");
        }

        // 事务提交后设置 Redis 幂等标记（C1 修复：避免事务回滚后标记残留）
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    stringRedisTemplate.opsForValue().setIfAbsent(payKey, "1", 30, java.util.concurrent.TimeUnit.DAYS);
                } catch (Exception e) {
                    log.error("Failed to set Redis payment marker after commit, orderId={}", orderId, e);
                }
            }
        });

        // 真实库存扣减（数据库原子操作，利用 WHERE stock >= ? 防超卖）
        var itemQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.OrderItem>();
        itemQw.eq(com.pzhu.mall.modules.order.entity.OrderItem::getOrderId, orderId);
        List<com.pzhu.mall.modules.order.entity.OrderItem> items = orderItemMapper.selectList(itemQw);
        for (com.pzhu.mall.modules.order.entity.OrderItem item : items) {
            // F-14 修复：存量订单支付走快照语义扣减（不带 is_deleted 条件）——下单时已按
            // 当时 SKU 快照预留库存，商家事后软删 SKU/商品不应让存量订单永远支付失败；
            // stock >= ? 原子防超卖条件保留，真实库存不足仍报错。
            if (item.getSkuId() != null) {
                boolean ok = skuMapper.deductStockForOrder(item.getSkuId(), item.getQuantity());
                if (!ok) {
                    throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH, "商品库存不足");
                }
                // O-04 修复：同步更新 Product.stock 使用原子 UPDATE（GREATEST 防负），
                // 替代原"selectById + setStock + updateById"读改写——并发支付同一商品不同 SKU 时
                // 读改写会丢失更新导致商品总库存漂移。
                int synced = productMapper.deductStockUncheckedForOrder(item.getProductId(), item.getQuantity());
                if (synced == 0) {
                    // 商品行已不存在（硬删）时同步无从落账，记录告警便于对账（SKU 账面已扣减）
                    log.warn("[订单] 支付同步商品总库存未命中 orderId={} productId={} qty={}",
                            orderId, item.getProductId(), item.getQuantity());
                }
            } else {
                // H-4 修复：单规格商品走商品级原子扣减（UPDATE ... WHERE stock >= ?），
                // 原实现此分支无任何数据库扣减，Redis 预扣减丢失后即可无限超卖
                boolean ok = productMapper.deductStockForOrder(item.getProductId(), item.getQuantity());
                if (!ok) {
                    throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH, "商品库存不足");
                }
            }
            // 审计修复（P0-3）：支付成功后原子累加商品销量（赠品行不计销量）。
            // 原实现全链路从未累加 product.sales，"按销量排序"与热销推荐恒为 0。
            if (!Integer.valueOf(1).equals(item.getIsGift()) && item.getProductId() != null
                    && item.getQuantity() != null && item.getQuantity() > 0) {
                productMapper.incrementSales(item.getProductId(), item.getQuantity());
            }
        }

        // 积分正记录（按实付金额 1:1）
        pointsService.settleEarn(orderId, order.getUserId(), order.getPayAmount());

        // O-05 修复：支付记录落库（payment 表，任务书 7.3"支付记录管理"）。
        // 支付流水号复用订单号（订单号全局唯一且与支付一一对应），状态=1 成功。
        com.pzhu.mall.modules.order.entity.Payment payment = new com.pzhu.mall.modules.order.entity.Payment();
        payment.setOrderId(orderId);
        payment.setPayNo(order.getOrderNo());
        payment.setAmount(order.getPayAmount());
        payment.setPayType(payType);
        payment.setStatus(1);
        payment.setCallbackTime(LocalDateTime.now());
        payment.setCreateTime(LocalDateTime.now());
        paymentMapper.insert(payment);
        // #18：购买行为(type=3)移到支付成功后记录（排除赠品，事务提交后 best-effort 执行）
        if (behaviorService != null) {
            final Long payUserId = order.getUserId();
            final List<Long> purchasedProductIds = new java.util.ArrayList<>();
            for (com.pzhu.mall.modules.order.entity.OrderItem item : items) {
                if (Integer.valueOf(1).equals(item.getIsGift())) continue;
                if (item.getProductId() != null) purchasedProductIds.add(item.getProductId());
            }
            if (!purchasedProductIds.isEmpty()) {
                com.pzhu.mall.common.util.AfterCommitExecutor.run(() -> {
                    for (Long pid : purchasedProductIds) {
                        try {
                            behaviorService.record(payUserId, pid, 3);
                        } catch (Exception e) {
                            log.warn("[订单] 支付购买行为埋点失败（不影响支付）orderId={} productId={}", orderId, pid, e);
                        }
                    }
                }, "支付购买行为埋点 orderId=" + orderId);
            }
        }
        // 审计修复（P2）：返回真实落库的支付流水号（payment.pay_no = 订单号），
        // 替代 Controller 原先伪造的 "PAY"+currentTimeMillis（对账时查不到该流水号）
        return payment.getPayNo();
    }

    /** #13 F-08：拆单结果（成功订单 + 失败店铺提示）。 */
    public static class CreateOrderResult {
        private final List<OrderVO> orders;
        private final List<String> failedShops;

        public CreateOrderResult(List<OrderVO> orders, List<String> failedShops) {
            this.orders = orders != null
                    ? java.util.Collections.unmodifiableList(new java.util.ArrayList<>(orders))
                    : java.util.Collections.emptyList();
            this.failedShops = failedShops != null
                    ? java.util.Collections.unmodifiableList(new java.util.ArrayList<>(failedShops))
                    : java.util.Collections.emptyList();
        }

        public List<OrderVO> getOrders() {
            return java.util.Collections.unmodifiableList(new java.util.ArrayList<>(orders));
        }

        public List<String> getFailedShops() {
            return java.util.Collections.unmodifiableList(new java.util.ArrayList<>(failedShops));
        }
        public boolean isPartialFailure() { return !failedShops.isEmpty(); }
    }

    /** #25 N-11：已支付目标状态集合（重复支付幂等成功的判定口径）。 */
    private static boolean isPaidStatus(Integer status) {
        return status != null && (status == 1 || status == 2 || status == 3 || status == 4 || status == 6);
    }

    /** #25 N-11：查询已支付订单的原支付流水号；历史缺失支付记录时回退订单号（与支付流水口径一致）。 */
    private String findExistingPayNo(Order order) {
        if (paymentMapper != null && order != null && order.getId() != null) {
            com.pzhu.mall.modules.order.entity.Payment payment = paymentMapper.selectOne(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<
                            com.pzhu.mall.modules.order.entity.Payment>()
                            .eq(com.pzhu.mall.modules.order.entity.Payment::getOrderId, order.getId())
                            .orderByDesc(com.pzhu.mall.modules.order.entity.Payment::getId)
                            .last("LIMIT 1")
            );
            if (payment != null && payment.getPayNo() != null && !payment.getPayNo().isBlank()) {
                return payment.getPayNo();
            }
        }
        return order != null ? order.getOrderNo() : null;
    }

    /**
     * 评价订单项。
     */
    public void review(Long orderItemId, Integer rating, String content) {
        Long userId = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        OrderItem item = orderItemMapper.selectById(orderItemId);
        if (item == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // M-01 修复：赠品行（is_gift=1）不可单独评价（docs/13：前端不展示入口，后端兜底拦截）
        if (item.getIsGift() != null && item.getIsGift() == 1) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "赠品不支持单独评价");
        }

        // 写入 review 表（幂等：同一订单项只能评价一次）
        reviewService.submit(orderItemId, userId, rating, content, null);

        // 记录评价行为（behaviorType=4，仅好评计入，rating>=4）
        // 审计修复（P1-11）：埋点为 best-effort，异常不得让已成功提交的评价接口返回 500
        if (rating != null && rating >= 4) {
            try {
                behaviorService.record(userId, item.getProductId(), 4);
            } catch (Exception e) {
                log.warn("[评价] 评价行为埋点失败（不影响评价）orderItemId={} productId={}",
                        orderItemId, item.getProductId(), e);
            }
        }
    }

    /** 第10批 P0：单订单已通过退款总额（refundMapper 为空时按 0 兜底）。 */
    private BigDecimal sumApprovedRefundAmount(Long orderId) {
        return sumApprovedRefundAmounts(java.util.Collections.singletonList(orderId))
                .getOrDefault(orderId, BigDecimal.ZERO);
    }

    /** 第10批 P0：批量统计订单已审核通过（status=1）退款总额。 */
    private java.util.Map<Long, BigDecimal> sumApprovedRefundAmounts(java.util.Collection<Long> orderIds) {
        if (refundMapper == null || orderIds == null || orderIds.isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        List<com.pzhu.mall.modules.order.entity.Refund> refunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.Refund>()
                        .in(com.pzhu.mall.modules.order.entity.Refund::getOrderId, orderIds)
                        .eq(com.pzhu.mall.modules.order.entity.Refund::getStatus, 1)
        );
        java.util.Map<Long, BigDecimal> sums = new java.util.HashMap<>();
        if (refunds != null) {
            for (com.pzhu.mall.modules.order.entity.Refund r : refunds) {
                if (r.getOrderId() != null && r.getAmount() != null
                        && r.getAmount().compareTo(BigDecimal.ZERO) > 0) {
                    sums.merge(r.getOrderId(), r.getAmount(), BigDecimal::add);
                }
            }
        }
        return sums;
    }

    /** #17：商品金额 = 订单总额(商品+运费) - 运费，缺失按 0 处理且不为负 */
    private static BigDecimal calcGoodsAmount(Order order) {
        BigDecimal total = order.getTotalAmount() != null ? order.getTotalAmount() : BigDecimal.ZERO;
        BigDecimal freight = order.getFreightAmount() != null ? order.getFreightAmount() : BigDecimal.ZERO;
        return total.subtract(freight).max(BigDecimal.ZERO);
    }

    private OrderVO toVO(Order order) {
        OrderVO vo = new OrderVO();
        vo.setOrderId(order.getId());
        vo.setOrderNo(order.getOrderNo());
        vo.setShopId(order.getShopId());
        vo.setTotalAmount(order.getTotalAmount());
        vo.setGoodsAmount(calcGoodsAmount(order));
        vo.setFreightAmount(order.getFreightAmount());
        vo.setPromotionDiscountAmount(order.getPromotionDiscountAmount());
        vo.setCouponDiscountAmount(order.getCouponDiscountAmount());
        vo.setPointsDeductAmount(order.getPointsDeductAmount());
        vo.setDiscountAmount(order.getDiscountAmount());
        vo.setPayAmount(order.getPayAmount());
        BigDecimal refunded = sumApprovedRefundAmount(order.getId());
        BigDecimal pay = order.getPayAmount() != null ? order.getPayAmount() : BigDecimal.ZERO;
        vo.setRefundedAmount(refunded);
        vo.setRemainingRefundableAmount(pay.subtract(refunded).max(BigDecimal.ZERO));
        vo.setStatus(order.getStatus());
        vo.setStatusText(STATUS_MAP.getOrDefault(order.getStatus(), "未知"));
        vo.setAddressSnapshot(order.getAddressSnapshot());
        vo.setPayType(order.getPayType());
        vo.setPayTime(order.getPayTime());
        vo.setCompleteTime(order.getCompleteTime());
        vo.setRemark(order.getRemark());
        vo.setCreateTime(order.getCreateTime());

        // Load order items
        var itemQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.OrderItem>();
        itemQw.eq(com.pzhu.mall.modules.order.entity.OrderItem::getOrderId, order.getId());
        List<com.pzhu.mall.modules.order.entity.OrderItem> items = orderItemMapper.selectList(itemQw);
        if (items != null) {
            // 审计修复（P1-6）：批量查 SKU 回填规格描述（单次 IN 查询），供商家/消费者详情页展示"规格"
            java.util.Map<Long, String> skuSpecMap = java.util.Collections.emptyMap();
            java.util.List<Long> skuIds = items.stream()
                    .map(com.pzhu.mall.modules.order.entity.OrderItem::getSkuId)
                    .filter(java.util.Objects::nonNull)
                    .distinct()
                    .collect(java.util.stream.Collectors.toList());
            if (!skuIds.isEmpty()) {
                java.util.Map<Long, String> tmp = new java.util.HashMap<>(skuIds.size() * 2);
                java.util.List<com.pzhu.mall.modules.product.entity.Sku> skuList = skuMapper.selectBatchIds(skuIds);
                if (skuList != null) {
                    for (com.pzhu.mall.modules.product.entity.Sku sku : skuList) {
                        if (sku != null && sku.getId() != null) {
                            tmp.put(sku.getId(), sku.getSpecJson());
                        }
                    }
                }
                skuSpecMap = tmp;
            }
            final java.util.Map<Long, String> specMap = skuSpecMap;
            // 审计修复：批量查 review 表回填"已评价"标识（单次 IN 查询），
            // 替代前端按 productId 逐个拉评价列表再匹配 orderItemId 的 N+1 + 分页截断探测
            java.util.Set<Long> rawReviewedItemIds = items.isEmpty()
                    ? java.util.Collections.emptySet()
                    : reviewService.selectReviewedOrderItemIds(
                            items.stream()
                                    .map(com.pzhu.mall.modules.order.entity.OrderItem::getId)
                                    .filter(java.util.Objects::nonNull)
                                    .collect(java.util.stream.Collectors.toList()));
            final java.util.Set<Long> reviewedItemIds = rawReviewedItemIds != null
                    ? rawReviewedItemIds : java.util.Collections.emptySet();
            // #16/#18：回填已通过行级退款数量、refunded 标识与剩余可退金额上限（与 RefundService 分摊口径一致）
            java.util.List<com.pzhu.mall.modules.order.entity.Refund> approvedRefunds = refundMapper == null
                    ? java.util.Collections.emptyList()
                    : refundMapper.selectList(
                            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.Refund>()
                                    .eq(com.pzhu.mall.modules.order.entity.Refund::getOrderId, order.getId())
                                    .eq(com.pzhu.mall.modules.order.entity.Refund::getStatus, 1));
            if (approvedRefunds == null) approvedRefunds = java.util.Collections.emptyList();
            java.util.Map<Long, Integer> refundedQtyByItem = new java.util.HashMap<>();
            java.math.BigDecimal approvedTotal = java.math.BigDecimal.ZERO;
            for (com.pzhu.mall.modules.order.entity.Refund r : approvedRefunds) {
                if (r.getAmount() != null) approvedTotal = approvedTotal.add(r.getAmount());
                if (r.getOrderItemId() != null) {
                    int legacyQty = 0;
                    for (com.pzhu.mall.modules.order.entity.OrderItem it : items) {
                        if (r.getOrderItemId().equals(it.getId()) && it.getQuantity() != null) legacyQty = it.getQuantity();
                    }
                    int q = (r.getQuantity() != null && r.getQuantity() > 0) ? r.getQuantity() : legacyQty;
                    refundedQtyByItem.merge(r.getOrderItemId(), q, Integer::sum);
                }
            }
            java.math.BigDecimal payForRefund = order.getPayAmount() != null ? order.getPayAmount() : java.math.BigDecimal.ZERO;
            final java.math.BigDecimal remainingOverall = payForRefund.subtract(approvedTotal).max(java.math.BigDecimal.ZERO);
            // 订单分摊分母：totalAmount（商品+运费），缺失时用非赠品行原价 + 运费
            java.math.BigDecimal denominator = order.getTotalAmount();
            if (denominator == null || denominator.compareTo(java.math.BigDecimal.ZERO) <= 0) {
                java.math.BigDecimal goods = java.math.BigDecimal.ZERO;
                for (com.pzhu.mall.modules.order.entity.OrderItem it : items) {
                    if (Integer.valueOf(1).equals(it.getIsGift())) continue;
                    if (it.getPrice() != null && it.getQuantity() != null) {
                        goods = goods.add(it.getPrice().multiply(new java.math.BigDecimal(it.getQuantity())));
                    }
                }
                java.math.BigDecimal freight = order.getFreightAmount() != null ? order.getFreightAmount() : java.math.BigDecimal.ZERO;
                denominator = goods.add(freight);
            }
            int refundedQtyTotal = 0;
            java.util.Map<Long, Boolean> itemFullyRefunded = new java.util.HashMap<>();
            java.util.Map<Long, java.math.BigDecimal> itemRefundable = new java.util.HashMap<>();
            java.util.Map<Long, Integer> itemRefundedQtyMap = new java.util.HashMap<>();
            for (com.pzhu.mall.modules.order.entity.OrderItem it : items) {
                if (it.getId() == null) continue;
                int totalQty = it.getQuantity() != null ? it.getQuantity() : 0;
                int refundedQty = refundedQtyByItem.getOrDefault(it.getId(), 0);
                boolean gift = Integer.valueOf(1).equals(it.getIsGift());
                if (!gift) refundedQtyTotal += Math.min(refundedQty, totalQty);
                int remainingQty = Math.max(0, totalQty - refundedQty);
                itemRefundedQtyMap.put(it.getId(), Math.min(refundedQty, totalQty));
                itemFullyRefunded.put(it.getId(), totalQty > 0 && remainingQty <= 0);
                if (gift || remainingQty <= 0 || totalQty <= 0) {
                    itemRefundable.put(it.getId(), java.math.BigDecimal.ZERO);
                    continue;
                }
                boolean otherRemaining = false;
                for (com.pzhu.mall.modules.order.entity.OrderItem other : items) {
                    if (other.getId() == null || other.getId().equals(it.getId())) continue;
                    if (Integer.valueOf(1).equals(other.getIsGift())) continue;
                    int otQty = other.getQuantity() != null ? other.getQuantity() : 0;
                    int oRem = otQty - refundedQtyByItem.getOrDefault(other.getId(), 0);
                    if (oRem > 0) { otherRemaining = true; break; }
                }
                java.math.BigDecimal lineAmount = it.getPrice() != null
                        ? it.getPrice().multiply(new java.math.BigDecimal(totalQty)) : java.math.BigDecimal.ZERO;
                java.math.BigDecimal cap;
                if (denominator.compareTo(java.math.BigDecimal.ZERO) <= 0 || payForRefund.compareTo(java.math.BigDecimal.ZERO) <= 0) {
                    cap = lineAmount.min(remainingOverall);
                } else {
                    java.math.BigDecimal fullAllocated = lineAmount.multiply(payForRefund)
                            .divide(denominator, 2, java.math.RoundingMode.DOWN);
                    if (!otherRemaining) {
                        cap = remainingOverall;
                    } else if (remainingQty < totalQty) {
                        cap = fullAllocated.multiply(new java.math.BigDecimal(remainingQty))
                                .divide(new java.math.BigDecimal(totalQty), 2, java.math.RoundingMode.DOWN);
                    } else {
                        cap = fullAllocated;
                    }
                    cap = cap.min(remainingOverall);
                }
                itemRefundable.put(it.getId(), cap.max(java.math.BigDecimal.ZERO));
            }
            vo.setRefundedQuantity(refundedQtyTotal);
            vo.setItems(items.stream().map(item -> {
                OrderItemVO iv = new OrderItemVO();
                iv.setId(item.getId());
                iv.setProductId(item.getProductId());
                iv.setSkuId(item.getSkuId());
                iv.setProductName(item.getProductNameSnapshot());
                iv.setProductImage(item.getProductImageSnapshot());
                iv.setPrice(item.getPrice());
                iv.setQuantity(item.getQuantity());
                iv.setIsGift(item.getIsGift());
                iv.setRefunded(item.getId() != null && Boolean.TRUE.equals(itemFullyRefunded.get(item.getId())));
                int iq = item.getQuantity() != null ? item.getQuantity() : 0;
                int ir = item.getId() != null ? itemRefundedQtyMap.getOrDefault(item.getId(), 0) : 0;
                iv.setRefundedQuantity(ir);
                iv.setRemainingQuantity(Math.max(0, iq - ir));
                iv.setRefundableAmount(item.getId() != null ? itemRefundable.get(item.getId()) : java.math.BigDecimal.ZERO);
                iv.setSpecText(item.getSpecSnapshot() != null && !item.getSpecSnapshot().isBlank()
                        ? item.getSpecSnapshot()
                        : (item.getSkuId() != null ? specMap.get(item.getSkuId()) : null));
                iv.setReviewed(item.getId() != null && reviewedItemIds.contains(item.getId()));
                return iv;
            }).collect(java.util.stream.Collectors.toList()));
        }

        return vo;
    }

    /**
     * 批量转换，避免 N+1 查询。
     * 先一次性查出所有 orderId 对应的 order items，再分组构建 VO。
     */
    private List<OrderVO> toVOList(List<Order> orders) {
        if (orders.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        java.util.Set<Long> orderIds = orders.stream()
            .map(com.pzhu.mall.modules.order.entity.Order::getId)
            .collect(java.util.stream.Collectors.toSet());

        // 一次性查出所有 items，按 orderId 分组
        var itemQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.pzhu.mall.modules.order.entity.OrderItem>();
        itemQw.in(com.pzhu.mall.modules.order.entity.OrderItem::getOrderId, orderIds);
        List<com.pzhu.mall.modules.order.entity.OrderItem> allItems = orderItemMapper.selectList(itemQw);

        java.util.Map<Long, List<com.pzhu.mall.modules.order.entity.OrderItem>> itemsByOrder = allItems.stream()
            .collect(java.util.stream.Collectors.groupingBy(com.pzhu.mall.modules.order.entity.OrderItem::getOrderId));

        // 审计修复（P2）：批量回填 reviewed（与 toVO 同口径，单次 IN 查询）与 SKU 规格描述，避免列表页评价入口错乱
        java.util.Set<Long> rawReviewed = allItems.isEmpty()
                ? java.util.Collections.emptySet()
                : reviewService.selectReviewedOrderItemIds(allItems.stream()
                        .map(com.pzhu.mall.modules.order.entity.OrderItem::getId)
                        .filter(java.util.Objects::nonNull)
                        .collect(java.util.stream.Collectors.toList()));
        final java.util.Set<Long> reviewedItemIds = rawReviewed != null
                ? rawReviewed : java.util.Collections.emptySet();
        java.util.Map<Long, String> skuSpecMap = java.util.Collections.emptyMap();
        java.util.List<Long> allSkuIds = allItems.stream()
                .map(com.pzhu.mall.modules.order.entity.OrderItem::getSkuId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .collect(java.util.stream.Collectors.toList());
        if (!allSkuIds.isEmpty()) {
            java.util.Map<Long, String> tmp = new java.util.HashMap<>(allSkuIds.size() * 2);
            java.util.List<com.pzhu.mall.modules.product.entity.Sku> skuList = skuMapper.selectBatchIds(allSkuIds);
            if (skuList != null) {
                for (com.pzhu.mall.modules.product.entity.Sku sku : skuList) {
                    if (sku != null && sku.getId() != null) {
                        tmp.put(sku.getId(), sku.getSpecJson());
                    }
                }
            }
            skuSpecMap = tmp;
        }
        final java.util.Map<Long, String> specMap = skuSpecMap;
        // 第10批 P0：批量统计各订单已通过退款总额，回填剩余可退金额
        java.util.Map<Long, BigDecimal> refundedByOrder = sumApprovedRefundAmounts(orderIds);

        return orders.stream().map(order -> {
            OrderVO vo = new OrderVO();
            vo.setOrderId(order.getId());
            vo.setOrderNo(order.getOrderNo());
            vo.setShopId(order.getShopId());
            vo.setTotalAmount(order.getTotalAmount());
            vo.setGoodsAmount(calcGoodsAmount(order));
            vo.setFreightAmount(order.getFreightAmount());
            vo.setPromotionDiscountAmount(order.getPromotionDiscountAmount());
            vo.setCouponDiscountAmount(order.getCouponDiscountAmount());
            vo.setPointsDeductAmount(order.getPointsDeductAmount());
            vo.setDiscountAmount(order.getDiscountAmount());
            vo.setPayAmount(order.getPayAmount());
            BigDecimal refunded = refundedByOrder.getOrDefault(order.getId(), BigDecimal.ZERO);
            BigDecimal pay = order.getPayAmount() != null ? order.getPayAmount() : BigDecimal.ZERO;
            vo.setRefundedAmount(refunded);
            vo.setRemainingRefundableAmount(pay.subtract(refunded).max(BigDecimal.ZERO));
            vo.setStatus(order.getStatus());
            vo.setStatusText(STATUS_MAP.getOrDefault(order.getStatus(), "未知"));
            vo.setAddressSnapshot(order.getAddressSnapshot());
            vo.setPayType(order.getPayType());
            vo.setPayTime(order.getPayTime());
            vo.setCompleteTime(order.getCompleteTime());
            vo.setRemark(order.getRemark());
            vo.setCreateTime(order.getCreateTime());

            List<com.pzhu.mall.modules.order.entity.OrderItem> items = itemsByOrder.getOrDefault(order.getId(), java.util.Collections.emptyList());
            vo.setItems(items.stream().map(item -> {
                OrderItemVO iv = new OrderItemVO();
                iv.setId(item.getId());
                iv.setProductId(item.getProductId());
                iv.setSkuId(item.getSkuId());
                iv.setProductName(item.getProductNameSnapshot());
                iv.setProductImage(item.getProductImageSnapshot());
                iv.setPrice(item.getPrice());
                iv.setQuantity(item.getQuantity());
                iv.setIsGift(item.getIsGift());
                iv.setSpecText(item.getSpecSnapshot() != null && !item.getSpecSnapshot().isBlank()
                        ? item.getSpecSnapshot()
                        : (item.getSkuId() != null ? specMap.get(item.getSkuId()) : null));
                iv.setReviewed(item.getId() != null && reviewedItemIds.contains(item.getId()));
                return iv;
            }).collect(java.util.stream.Collectors.toList()));

            return vo;
        }).collect(java.util.stream.Collectors.toList());
    }
}
