package com.pzhu.mall.modules.order.service;

import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.marketing.service.PointsService;
import com.pzhu.mall.modules.order.dto.RefundApplyDTO;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.entity.OrderItem;
import com.pzhu.mall.modules.order.entity.Refund;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.RefundMapper;
import com.pzhu.mall.modules.order.vo.RefundVO;
import com.pzhu.mall.security.LoginUserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 退款/退货服务。
 */
@Service
public class RefundService {

    private static final Logger log = LoggerFactory.getLogger(RefundService.class);

    @Resource
    private RefundMapper refundMapper;

    @Resource
    private OrderMapper orderMapper;

    @Resource
    private OrderItemMapper orderItemMapper;

    @Resource
    private PointsService pointsService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private com.pzhu.mall.modules.product.mapper.ProductMapper productMapper;

    @Resource
    private com.pzhu.mall.modules.product.mapper.SkuMapper skuMapper;

    @Resource
    private com.pzhu.mall.modules.order.mapper.PaymentMapper paymentMapper;

    @Resource
    private com.pzhu.mall.modules.product.mapper.ReviewMapper reviewMapper;

    // F-04 修复：Redis 库存归还走 StockService（带锁 + 失败落补偿记录重试）；
    // 可选注入，未注入时回退到本类原有的直连归还（单测兼容）
    @Resource
    private com.pzhu.mall.modules.order.component.StockService stockService;

    /**
     * 审计修复（P1-9）：仅用于"历史退款单缺少 prev_order_status 快照"时，
     * 按是否已有物流记录推导申请前的订单状态（已发货 → 2，未发货 → 1）。
     */
    @Resource
    private com.pzhu.mall.modules.logistics.mapper.LogisticsMapper logisticsMapper;

    /** 退款幂等 key 过期时间（3 天） */
    private static final long REFUND_IDEMPOTENT_TTL_HOURS = 72;

    /** 售后申请时效（自订单完成起，天），可由 mall.refund.after-sale-days 覆盖 */
    @org.springframework.beans.factory.annotation.Value("${mall.refund.after-sale-days:15}")
    private int afterSaleDays = 15;

    /**
     * 审计修复（P0-2）：Redis 库存归还仅在 key 已存在时 INCRBY。
     * <p>原实现直接 {@code INCRBY}：key 不存在（Redis 预扣 key 未懒加载/已被失效）时会被
     * 初始化为 qty，等于把可售库存永久锁死为 qty（DB 实际库存远大于此），后续扣减全部报"库存不足"。
     * 改为 Lua 判 EXISTS，不存在则不动，留给下次扣减时由 DB 懒加载重建。</p>
     */
    private static final org.springframework.data.redis.core.script.DefaultRedisScript<Long> STOCK_RESTORE_IF_EXISTS_SCRIPT =
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                    "if redis.call('EXISTS', KEYS[1]) == 1 then return redis.call('INCRBY', KEYS[1], ARGV[1]) else return 0 end",
                    Long.class);

    /**
     * 归还 Redis 库存预扣 key（仅当 key 已存在时累加，key 不存在时不初始化）。
     */
    private void restoreRedisStockIfPresent(String key, int quantity) {
        stringRedisTemplate.execute(STOCK_RESTORE_IF_EXISTS_SCRIPT,
                java.util.Collections.singletonList(key), String.valueOf(quantity));
    }

    /**
     * 申请退款（幂等：同一订单 + 同一 orderItemId 不允许重复提交）。
     * <p>
     * 校验规则：
     * <ul>
     *   <li>H-7 修复：订单状态必须为待发货/已发货/已完成，其余状态不允许退款（状态3为已清理的死状态）。</li>
     *   <li>H-8 修复：同一订单存在进行中或已完成的退款记录时拒绝，防止重复退款。</li>
     *   <li>退款金额不能超过订单实付金额。</li>
     *   <li>赠品行（is_gift=1）不允许单独退款。</li>
     * </ul>
     */
    @Transactional(rollbackFor = Exception.class)
    public void apply(RefundApplyDTO dto) {
        // 1. 校验订单与用户归属
        Order order = orderMapper.selectById(dto.getOrderId());
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // H-01 修复：校验订单归属当前用户，防止 IDOR（任意用户可对他人订单发起退款）
        Long currentUserId = LoginUserContext.getCurrentUserId();
        if (order.getUserId() == null || !order.getUserId().equals(currentUserId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // H-7 修复：仅"待发货(1)/已发货(2)/已完成(4)"允许申请退款（状态3已废弃）。
        // 待付款(0)/已取消(5)订单没有支付事实，对其退款会造成非法状态迁移（如 5→7）
        int status = order.getStatus() != null ? order.getStatus() : -1;
        if (status != 1 && status != 2 && status != 4) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        // Issue #8（4A）：已完成订单仅可在完成后 15 天内申请售后（以完成时间 updateTime 为准）
        if (status == 4 && order.getUpdateTime() != null
                && java.time.LocalDateTime.now().isAfter(order.getUpdateTime().plusDays(afterSaleDays))) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "订单已完成超过 " + afterSaleDays + " 天，已超过售后申请时效");
        }
        // 第8批：仅拦截重复/并发退款——
        // 1) 行级退款：同一订单行存在待审核或已通过记录即拒绝，其他行可在上一笔部分退款审核通过后继续申请；
        // 2) 整单退款（F-12 修复）：仅被"任一待审核退款"或"已通过的整单退款"阻塞；
        //    已通过的行级退款不阻塞整单退剩余金额（原实现任一已通过记录即拒绝，
        //    与"整单金额必须等于实付"叠加后部分退款后的整单入口恒失败）。
        var duplicateQw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                .eq(Refund::getOrderId, dto.getOrderId());
        if (dto.getOrderItemId() != null) {
            // #16：行级允许多次退同一行剩余数量，仅阻塞：同行待审核、整单待审核/已通过
            Long orderItemId = dto.getOrderItemId();
            duplicateQw.and(w -> w.eq(Refund::getStatus, 0)
                    .and(x -> x.eq(Refund::getOrderItemId, orderItemId).or().isNull(Refund::getOrderItemId))
                    .or(x -> x.eq(Refund::getStatus, 1).isNull(Refund::getOrderItemId)));
        } else {
            duplicateQw.and(w -> w.eq(Refund::getStatus, 0)
                    .or(ww -> ww.eq(Refund::getStatus, 1).isNull(Refund::getOrderItemId)));
        }
        Long existing = refundMapper.selectCount(duplicateQw);
        if (existing != null && existing > 0) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "该订单或商品行已有退款记录，请勿重复申请");
        }
        if (dto.getAmount() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退款金额不能为空");
        }
        // L-06 修复：退款金额拒绝超精度（服务层校验为权威口径，覆盖非 Controller 调用方；
        // DTO 另有 @Digits 做声明式拦截）。超 2 位小数直接拒绝而非静默舍入，
        // 避免申请金额与落库金额（DECIMAL(10,2) 舍入后）不一致；末尾零（如 10.990）视为 2 位精度并归一化。
        BigDecimal payAmount = order.getPayAmount() != null ? order.getPayAmount() : BigDecimal.ZERO;
        boolean zeroPayOrder = payAmount.compareTo(BigDecimal.ZERO) <= 0;
        // #25 S-8/L-3：0 元订单（全额积分/优惠券抵扣）允许申请退货退款，金额只能为 0
        if (dto.getAmount() == null || (!zeroPayOrder && dto.getAmount().compareTo(BigDecimal.ZERO) <= 0)
                || (zeroPayOrder && dto.getAmount().compareTo(BigDecimal.ZERO) < 0)
                || (zeroPayOrder && dto.getAmount().compareTo(BigDecimal.ZERO) > 0)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    zeroPayOrder ? "0元订单退款金额只能为0" : "退款金额必须大于 0");
        }
        // L-06 修复：退款金额拒绝超精度（服务层校验为权威口径，覆盖非 Controller 调用方；
        // DTO 另有 @Digits 做声明式拦截）。超 2 位小数直接拒绝而非静默舍入，
        // 避免申请金额与落库金额（DECIMAL(10,2) 舍入后）不一致；末尾零（如 10.990）视为 2 位精度并归一化。
        BigDecimal amount = dto.getAmount() == null ? BigDecimal.ZERO : dto.getAmount().stripTrailingZeros();
        if (amount.scale() > 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退款金额最多保留2位小数");
        }
        amount = amount.setScale(2);
        // 第10批 P0：累计已通过退款不得超过订单实付，剩余可退金额对所有退款方式统一生效
        BigDecimal approvedTotal = sumApprovedRefundAmount(dto.getOrderId());
        BigDecimal remainingRefundable = zeroPayOrder ? BigDecimal.ZERO : payAmount.subtract(approvedTotal);
        if (!zeroPayOrder && remainingRefundable.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "订单已无可退金额");
        }
        if (amount.compareTo(remainingRefundable) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "退款金额不能超过剩余可退金额 " + remainingRefundable.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() + " 元");
        }
        // 退款类型只允许 1=仅退款 / 2=退货退款，缺省按 1 处理
        Integer refundType = dto.getType() == null ? Integer.valueOf(1) : dto.getType();
        if (refundType != 1 && refundType != 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退款类型不合法");
        }
        // F-12 修复：整单退款（orderItemId 为空）金额必须等于"剩余可退金额"（实付 − 已通过退款累计）。
        // 无部分退款时剩余可退即实付全额，仍禁止"退 0.01 元却按整单结清"；
        // 已有部分退款时可整单退剩余部分（原实现要求等于实付，与剩余上限互斥恒失败）。
        if (dto.getOrderItemId() == null) {
            if (amount.compareTo(remainingRefundable) != 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "整单退款金额必须等于剩余可退金额 " + remainingRefundable.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() + " 元");
            }
        }

        // 2. 赠品行排除：若指定了 orderItemId，检查是否为赠品，并校验/默认退款数量（#16）
        Integer refundQtyForLine = null;
        if (dto.getOrderItemId() != null) {
            OrderItem item = orderItemMapper.selectById(dto.getOrderItemId());
            if (item == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND);
            }
            // M-04 修复：校验订单行归属于当前订单，防止引用他人订单的行
            if (item.getOrderId() == null || !item.getOrderId().equals(dto.getOrderId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "订单行不属于该订单");
            }
            if (item.getIsGift() != null && item.getIsGift() == 1) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "赠品不允许单独退款");
            }
            int totalQty = item.getQuantity() != null ? item.getQuantity() : 0;
            int alreadyQty = sumApprovedRefundedQuantity(dto.getOrderId(), item, null);
            int remainingQty = totalQty - alreadyQty;
            if (remainingQty <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "该商品已全部退款");
            }
            int reqQty = dto.getQuantity() == null ? remainingQty : dto.getQuantity();
            if (reqQty <= 0 || reqQty > remainingQty) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "退款数量必须在 1~" + remainingQty + " 之间");
            }
            refundQtyForLine = reqQty;
            // F-05 修复 + #16：行级退款上限 = 该行实付分摊额 × 本次退款数量/该行数量；
            // 退完最后一行剩余数量时吸收尾差，等于订单剩余可退金额
            BigDecimal lineAmount = (item.getPrice() != null && totalQty > 0)
                    ? item.getPrice().multiply(new BigDecimal(totalQty))
                    : BigDecimal.ZERO;
            BigDecimal maxAllowed = computeLineRefundCap(order, item, lineAmount, remainingRefundable, reqQty);
            if (amount.compareTo(maxAllowed) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "行级退款金额不能超过该商品可退上限 " + maxAllowed.toPlainString() + " 元");
            }
        }

        // O-02 修复：幂等键移至全部校验通过后写入。
        // 此前在校验前 SET NX，校验失败（金额超限/状态不符/赠品）后同订单 72h 内无法重试。
        String idempotentKey = RedisKeyPrefix.ORDER + ":refund:apply:" + dto.getOrderId() + ":" + (dto.getOrderItemId() != null ? dto.getOrderItemId() : "all");
        // #25 S-6：Redis 幂等键写入失败（故障）时降级放行，由 DB 查重 + 订单状态 CAS 兜底
        Boolean alreadyApplied = null;
        boolean redisIdempotentActive = false;
        try {
            alreadyApplied = stringRedisTemplate.opsForValue().setIfAbsent(
                    idempotentKey, "1", REFUND_IDEMPOTENT_TTL_HOURS, TimeUnit.HOURS);
            redisIdempotentActive = true;
        } catch (Exception e) {
            log.warn("[退款] Redis 幂等键写入失败，降级依赖 DB 查重与状态 CAS key={}", idempotentKey, e);
        }
        if (Boolean.FALSE.equals(alreadyApplied)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "已提交过退款申请，请勿重复操作");
        }
        // 第7批 P2-4：事务回滚/异常未提交时自动释放幂等键，防止失败后 72h 内无法再次申请
        if (redisIdempotentActive && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != TransactionSynchronization.STATUS_COMMITTED) {
                        try {
                            stringRedisTemplate.delete(idempotentKey);
                        } catch (Exception e) {
                            log.warn("[退款] 事务未提交释放幂等键失败 key={}（TTL 到期自动释放）", idempotentKey, e);
                        }
                    }
                }
            });
        }

        // 3. 创建退款记录
        Refund refund = new Refund();
        refund.setOrderId(dto.getOrderId());
        refund.setOrderItemId(dto.getOrderItemId());
        refund.setType(refundType);
        refund.setReason(dto.getReason());
        // L-06：落库金额为归一化后的 2 位小数金额，与校验口径一致
        refund.setAmount(amount);
        refund.setQuantity(refundQtyForLine);
        refund.setStatus(0); // 待审核
        // 审计修复（P1-9）：快照申请前的订单状态，供审核拒绝时还原
        refund.setPrevOrderStatus(status);
        refundMapper.insert(refund);

        // 审计修复（P1-9）：申请退款即把订单置为"退款中(6)"，使消费者端"退款中"Tab 可见，
        // 同时阻止并发重复申请 / 确认收货等状态迁移。
        // 原子更新（WHERE status = 申请时读到的状态）防并发覆盖；失败则回滚本次退款单。
        int statusUpdated = orderMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                        .set(Order::getStatus, 6)
                        .eq(Order::getId, dto.getOrderId())
                        .eq(Order::getStatus, status)
        );
        if (statusUpdated == 0) {
            // 释放幂等键，允许用户刷新后重试（事务回滚不会回滚 Redis 键）
            try {
                stringRedisTemplate.delete(idempotentKey);
            } catch (Exception e) {
                log.warn("[退款] 订单状态变化后释放幂等键失败 key={}（TTL 到期自动释放）", idempotentKey, e);
            }
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID, "订单状态已变化，请刷新后重试");
        }
    }

    /**
     * #25 S-7：审核状态回写未命中时自愈——若历史退款单对应订单曾被置 7（已退款）
     * 但实际存在评价（说明订单已完成且有售后/误置），还原为 4（已完成）。
     */
    private void restoreOrderStatusSelfHeal(Order order) {
        try {
            if (order == null || order.getId() == null) {
                return;
            }
            Order latest = orderMapper.selectById(order.getId());
            if (latest == null || latest.getStatus() == null || latest.getStatus() != 7 || reviewMapper == null) {
                return;
            }
            Long reviewCount = reviewMapper.selectCount(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<
                            com.pzhu.mall.modules.product.entity.Review>()
                            .eq(com.pzhu.mall.modules.product.entity.Review::getUserId, latest.getUserId())
                            .inSql(com.pzhu.mall.modules.product.entity.Review::getOrderItemId,
                                    "SELECT id FROM order_item WHERE order_id = " + latest.getId()));
            if (reviewCount != null && reviewCount > 0) {
                orderMapper.update(null,
                        new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                                .set(Order::getStatus, 4)
                                .eq(Order::getId, latest.getId())
                                .eq(Order::getStatus, 7));
                log.warn("[退款] 历史单 status=7 但已有评价，已自愈还原为 4 orderId={}", latest.getId());
            }
        } catch (Exception e) {
            log.warn("[退款] 订单状态自愈失败 orderId={}", order != null ? order.getId() : null, e);
        }
    }

    /**
     * 商家审核退款（校验店铺归属）。
     * <p>
     * 审核通过时：
     * <ul>
     *   <li>更新退款状态为已通过。</li>
     *   <li>同步更新订单状态为"已退款"（status=7）。</li>
     *   <li>调用 PointsService.clawback 扣回该订单产生的积分。</li>
     *   <li>H-5 修复：调用 PointsService.refundDeduct 返还下单时抵扣的积分。</li>
     * </ul>
     *
     * @param shopId 商家店铺 ID，用于校验退款订单归属
     */
    @Transactional(rollbackFor = Exception.class)
    public void audit(Long refundId, Boolean approved, String handleRemark, Long shopId) {
        Refund refund = refundMapper.selectById(refundId);
        if (refund == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }

        // 校验订单店铺归属（必须在幂等返回前完成，防止越权探测退款状态）
        Order order = orderMapper.selectById(refund.getOrderId());
        if (order == null || !order.getShopId().equals(shopId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }

        // #25 N-11：同结论重复审核幂等成功；相反结论仍视为冲突
        int newStatus = Boolean.TRUE.equals(approved) ? 1 : 2;
        if (refund.getStatus() != null && refund.getStatus() != 0) {
            if (refund.getStatus() == newStatus) {
                return;
            }
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }

        // M7 修复：原子更新，WHERE status=0 防重复审核
        boolean updated = refundMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Refund>()
                        .set(Refund::getStatus, newStatus)
                        .set(Refund::getHandleRemark, handleRemark)
                        .eq(Refund::getId, refundId)
                        .eq(Refund::getStatus, 0)
        ) > 0;
        if (!updated) {
            // #25 N-11：并发复查，若已被同结论请求审核完成则幂等成功（不再执行任何资金/库存/积分副作用）
            Refund latest = refundMapper.selectById(refundId);
            if (latest != null && latest.getStatus() != null && latest.getStatus() == newStatus) {
                return;
            }
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }

        if (approved) {
            // 第10批 P1：记录审核前是否已完成退款，防止赠品库存重复回滚
            boolean wasFullyRefundedStatus = order.getStatus() != null && order.getStatus() == 7;
            boolean wholeOrderRefund = refund.getOrderItemId() == null;
            // F-12 修复：整单退款前是否已有已通过的行级退款（部分退款后整单退剩余场景）。
            // 有则库存回补须排除已退行、积分须按累计目标补齐，不能再走"无部分退款"的全额路径。
            boolean hasPriorApprovedLineRefund = wholeOrderRefund
                    && hasPriorApprovedLineRefund(refund);
            BigDecimal ratio = BigDecimal.ONE;
            boolean fullyRefunded = wholeOrderRefund;
            if (!wholeOrderRefund) {
                // F-05 修复：行级退款审核通过后，仅当订单所有非赠品行均已退款时，
                // 才把订单置为"已退款(7)"；否则还原申请前的订单状态，由后续退款单继续处理。
                ratio = computeRefundRatio(refund, order);
                fullyRefunded = isOrderFullyRefunded(refund, order);
            }

            if (fullyRefunded) {
                // 同步更新订单状态为"已退款"（原子更新，WHERE status != 7 防重复）
                if (order.getStatus() != 7) {
                    orderMapper.update(null,
                            new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                                    .set(Order::getStatus, 7)
                                    .eq(Order::getId, order.getId())
                                    .ne(Order::getStatus, 7)
                    );
                }
            } else {
                int restoreStatus = resolvePrevOrderStatus(refund, order);
                int restored = orderMapper.update(null,
                        new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                                .set(Order::getStatus, restoreStatus)
                                .eq(Order::getId, order.getId())
                                .eq(Order::getStatus, 6)
                );
                if (restored == 0) {
                    log.warn("[退款] 部分退款后还原订单状态未命中（订单已非退款中）refundId={} orderId={} status={}",
                            refundId, order.getId(), order.getStatus());
                    restoreOrderStatusSelfHeal(order);
                }
                // 行级追加退款不再受"同一订单只允许一笔审核中退款"之外的限制，释放幂等键允许继续申请
                // 第10批 P1：事务提交后再删 Redis 幂等键，避免事务回滚/并发请求读到未提交状态
                String applyKey = RedisKeyPrefix.ORDER + ":refund:apply:" + refund.getOrderId() + ":"
                        + refund.getOrderItemId();
                com.pzhu.mall.common.util.AfterCommitExecutor.run(() -> {
                    try {
                        stringRedisTemplate.delete(applyKey);
                    } catch (Exception e) {
                        log.warn("[退款] 部分退款后释放幂等键失败 key={}（TTL 到期后自动释放）", applyKey, e);
                    }
                }, "部分退款后释放幂等键 key=" + applyKey);
            }
            // Issue #8（1A）：仅退货退款(type=2)回补库存；仅退款(type=1)不退货不回补库存，避免可售库存虚增
            boolean isReturnRefund = refund.getType() != null && refund.getType() == 2;
            if (isReturnRefund) {
                // O-01 修复 + #16：仅退货退款(type=2)回补库存；行级按退款数量回补，整单按各行剩余数量回补
                if (wholeOrderRefund) {
                    restoreStockExcludingRefunded(order.getId(), refund.getId());
                } else {
                    int lineRefundQty = resolveRefundQuantity(refund, order);
                    restoreStock(order.getId(), refund.getOrderItemId(), lineRefundQty);
                }
                // 第10批 P1：逐件全退赠品时不重复退款，所有非赠品行均已退完则自动回滚赠品库存（仅一次）
                if (fullyRefunded && !wholeOrderRefund && !wasFullyRefundedStatus) {
                    restoreGiftStock(order.getId());
                }
            }
            // #25 S-9：回写支付记录状态（3-已退款 / 4-部分退款）
            if (paymentMapper != null) {
                try {
                    paymentMapper.update(null,
                            new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<
                                    com.pzhu.mall.modules.order.entity.Payment>()
                                    .set(com.pzhu.mall.modules.order.entity.Payment::getStatus,
                                            fullyRefunded ? 3 : 4)
                                    .eq(com.pzhu.mall.modules.order.entity.Payment::getOrderId, order.getId())
                                    .in(com.pzhu.mall.modules.order.entity.Payment::getStatus, 1, 3, 4));
                } catch (Exception e) {
                    log.warn("[退款] 回写 payment 状态失败（不影响退款主流程）orderId={}", order.getId(), e);
                }
            }
            // Issue #8（1A）+ #16：退款审核通过时按退款数量扣减销量（整单按未退剩余数量、行级按该行本次数量），
            // 与库存回补同事务；审核状态已原子置为 1，重复审核不会二次扣减
            if (wholeOrderRefund) {
                deductSalesExcludingRefunded(order.getId(), refund.getId());
            } else {
                deductSales(order.getId(), refund.getOrderItemId(), resolveRefundQuantity(refund, order));
            }
            // 积分结算：
            // - 整单退款 / 最终全部退完：走原有全额扣回与返还（带订单级幂等）
            // - 行级部分退款：按本次累计退款占比分摊，记录按订单聚合、目标值幂等（重复调用 delta=0）
            if (wholeOrderRefund || fullyRefunded) {
                if (wholeOrderRefund && !hasPriorApprovedLineRefund) {
                    pointsService.clawback(refund.getOrderId());
                    pointsService.refundDeduct(refund.getOrderId());
                } else {
                    // F-12：已有部分退款时 clawback/refundDeduct 的订单级幂等守卫会因
                    // type=3/type=4 流水已存在而整笔跳过，剩余积分永不结算；
                    // 改走累计目标值补齐路径（finalSettle=true 补到全额）。
                    pointsService.clawbackForRefund(refund.getOrderId(), BigDecimal.ONE, true);
                    pointsService.refundDeductForRefund(refund.getOrderId(), BigDecimal.ONE, true);
                }
            } else {
                pointsService.clawbackForRefund(refund.getOrderId(), ratio, false);
                pointsService.refundDeductForRefund(refund.getOrderId(), ratio, false);
            }
            // L2-05 规则声明：退款审核通过后优惠券不退还（券已核销，退款不恢复用券资格，
            // 与主流电商"退款退钱不退券"规则一致）；如后续需求要求按比例退券，在此补充实现
        } else {
            // 审计修复（P1-9）：审核拒绝后还原申请前的订单状态（仅当订单仍处于"退款中(6)"），
            // 否则订单会被永久卡在退款中，用户既看不到原状态也无法再次申请
            int restoreStatus = resolvePrevOrderStatus(refund, order);
            int restored = orderMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                            .set(Order::getStatus, restoreStatus)
                            .eq(Order::getId, order.getId())
                            .eq(Order::getStatus, 6)
            );
            if (restored == 0) {
                log.warn("[退款] 拒绝后还原订单状态未命中（订单已非退款中）refundId={} orderId={} status={}",
                        refundId, order.getId(), order.getStatus());
                restoreOrderStatusSelfHeal(order);
            }
            // 安全修复：审核拒绝后释放 Redis 幂等键，允许用户修正后重新申请
            // （此前拒绝后幂等键仍保留 72h，用户被无故锁死无法再次提交）
            String idempotentKey = RedisKeyPrefix.ORDER + ":refund:apply:" + refund.getOrderId() + ":"
                    + (refund.getOrderItemId() != null ? refund.getOrderItemId() : "all");
            // 第10批 P1：事务提交后再删除幂等键
            com.pzhu.mall.common.util.AfterCommitExecutor.run(() -> {
                try {
                    stringRedisTemplate.delete(idempotentKey);
                } catch (Exception e) {
                    log.warn("[退款] 释放幂等键失败 key={}（TTL 到期后自动释放）", idempotentKey, e);
                }
            }, "退款拒绝后释放幂等键 key=" + idempotentKey);
        }
    }

    /**
     * F-05 修复：计算行级退款上限（该行实付分摊额）。
     * <p>分摊公式：{@code lineAmount × payAmount / (goodsAmount + freight)}，其中
     * {@code goodsAmount + freight} 即订单 {@code totalAmount}（下单时写入，见 OrderGroupProcessor）；
     * 历史数据 totalAmount 缺失时按非赠品行金额之和 + freight 重算。</p>
     * <p>尾差处理：非最后一行向下取整到分（DOWN），保证各行上限之和不超过实付；
     * 最后一个未退的非赠品行上限直接取剩余可退金额，吸收分摊舍入尾差与运费份额，
     * 使全部行上限之和恰等于实付金额。分摊基数不可用（历史异常数据）时退回旧口径
     * {@code min(lineAmount, remainingRefundable)} 兜底。</p>
     */
    private BigDecimal computeLineRefundCap(Order order, OrderItem item, BigDecimal lineAmount,
                                            BigDecimal remainingRefundable, int refundQty) {
        BigDecimal payAmount = order.getPayAmount() != null ? order.getPayAmount() : BigDecimal.ZERO;
        List<OrderItem> items = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, order.getId())
        );
        BigDecimal denominator = order.getTotalAmount();
        if (denominator == null || denominator.compareTo(BigDecimal.ZERO) <= 0) {
            BigDecimal goodsAmount = BigDecimal.ZERO;
            if (items != null) {
                for (OrderItem i : items) {
                    if (i.getIsGift() != null && i.getIsGift() == 1) continue;
                    if (i.getPrice() != null && i.getQuantity() != null) {
                        goodsAmount = goodsAmount.add(i.getPrice().multiply(new BigDecimal(i.getQuantity())));
                    }
                }
            }
            BigDecimal freight = order.getFreightAmount() != null ? order.getFreightAmount() : BigDecimal.ZERO;
            denominator = goodsAmount.add(freight);
        }
        if (denominator.compareTo(BigDecimal.ZERO) <= 0 || payAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return lineAmount.min(remainingRefundable);
        }
        int totalQty = item.getQuantity() != null ? item.getQuantity() : 0;
        int remainingQty = totalQty - sumApprovedRefundedQuantity(order.getId(), item, null);
        // 本次把该行剩余数量全部退完，且该行是订单最后一个有剩余数量的非赠品行：吸收分摊尾差
        if (refundQty >= remainingQty && isLastUnrefundedNonGiftLine(order.getId(), item, items)) {
            return remainingRefundable;
        }
        BigDecimal fullAllocated = lineAmount.multiply(payAmount)
                .divide(denominator, 2, java.math.RoundingMode.DOWN);
        BigDecimal cap;
        if (totalQty > 0 && refundQty < totalQty) {
            cap = fullAllocated.multiply(new BigDecimal(refundQty))
                    .divide(new BigDecimal(totalQty), 2, java.math.RoundingMode.DOWN);
        } else {
            cap = fullAllocated;
        }
        return cap.min(remainingRefundable);
    }

    /** #16：某订单行已审核通过的累计退款数量（忽略 currentRefundId；历史无 quantity 的记录按整行数量计）。 */
    private int sumApprovedRefundedQuantity(Long orderId, OrderItem item, Long excludeRefundId) {
        List<Refund> approvedRefunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                        .eq(Refund::getOrderId, orderId)
                        .eq(Refund::getStatus, 1)
        );
        int sum = 0;
        if (approvedRefunds != null && item != null && item.getId() != null) {
            for (Refund r : approvedRefunds) {
                if (!item.getId().equals(r.getOrderItemId())) continue;
                if (excludeRefundId != null && java.util.Objects.equals(r.getId(), excludeRefundId)) continue;
                if (r.getQuantity() != null && r.getQuantity() > 0) {
                    sum += r.getQuantity();
                } else {
                    // 历史旧数据：整行退款（quantity 为空）按整行数量计
                    sum += item.getQuantity() != null ? item.getQuantity() : 0;
                }
            }
        }
        return sum;
    }

    /** #16：解析本次退款单实际退款数量（空/异常兜底整行数量）。 */
    private int resolveRefundQuantity(Refund refund, Order order) {
        if (refund.getOrderItemId() == null) return 0;
        OrderItem item = orderItemMapper.selectById(refund.getOrderItemId());
        int totalQty = item != null && item.getQuantity() != null ? item.getQuantity() : 0;
        if (refund.getQuantity() != null && refund.getQuantity() > 0) {
            return Math.min(refund.getQuantity(), totalQty);
        }
        return totalQty;
    }

    /**
     * F-05 尾差判定：该行是否为订单最后一个尚未退款的非赠品行
     * （其余非赠品行均已有已通过退款记录）。订单行数据不可用时返回 false（走公式分摊）。
     */
    private boolean isLastUnrefundedNonGiftLine(Long orderId, OrderItem item, List<OrderItem> items) {
        if (items == null || items.isEmpty() || item.getId() == null) {
            return false;
        }
        List<OrderItem> nonGiftItems = items.stream()
                .filter(i -> i.getIsGift() == null || i.getIsGift() != 1)
                .collect(Collectors.toList());
        if (nonGiftItems.isEmpty()) {
            return false;
        }
        List<Refund> approvedRefunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                        .eq(Refund::getOrderId, orderId)
                        .eq(Refund::getStatus, 1)
        );
        // #16：其他非赠品行必须"已退数量 = 行数量"才算全部退完（不能只看是否有退款记录）
        for (OrderItem i : nonGiftItems) {
            if (i.getId() == null || i.getId().equals(item.getId())) continue;
            int totalQty = i.getQuantity() != null ? i.getQuantity() : 0;
            if (sumApprovedRefundedQuantity(orderId, i, null) < totalQty) {
                return false;
            }
        }
        return true;
    }

    /**
     * 第10批 P0：统计订单已审核通过（status=1）的退款总额。
     */
    private BigDecimal sumApprovedRefundAmount(Long orderId) {
        List<Refund> approvedRefunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                        .eq(Refund::getOrderId, orderId)
                        .eq(Refund::getStatus, 1)
        );
        BigDecimal sum = BigDecimal.ZERO;
        if (approvedRefunds != null) {
            for (Refund r : approvedRefunds) {
                if (r.getAmount() != null && r.getAmount().compareTo(BigDecimal.ZERO) > 0) {
                    sum = sum.add(r.getAmount());
                }
            }
        }
        return sum;
    }

    /**
     * 第6批 P0-4：截至当前审核通过后，订单累计已通过退款金额占实付金额的比例（0~1），
     * 用于按占比分摊积分扣回/返还（多笔行级部分退款逐次累加，避免第二笔退款比例不累计）。
     */
    private BigDecimal computeRefundRatio(Refund refund, Order order) {
        if (order.getPayAmount() == null || order.getPayAmount().compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal approvedSum = BigDecimal.ZERO;
        List<Refund> approvedRefunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                        .eq(Refund::getOrderId, order.getId())
                        .eq(Refund::getStatus, 1)
        );
        if (approvedRefunds != null) {
            for (Refund r : approvedRefunds) {
                if (r.getAmount() != null && r.getAmount().compareTo(BigDecimal.ZERO) > 0) {
                    approvedSum = approvedSum.add(r.getAmount());
                }
            }
        }
        if (approvedSum.compareTo(BigDecimal.ZERO) <= 0 && refund.getAmount() != null) {
            approvedSum = refund.getAmount();
        }
        if (approvedSum.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal ratio = approvedSum.divide(order.getPayAmount(), 6, java.math.RoundingMode.HALF_UP);
        if (ratio.compareTo(BigDecimal.ZERO) < 0) {
            return BigDecimal.ZERO;
        }
        return ratio.compareTo(BigDecimal.ONE) > 0 ? BigDecimal.ONE : ratio;
    }

    /**
     * F-05 修复：判断当前行级退款审核通过后订单是否已全部退完——
     * 仅以"所有非赠品行均已有已通过(1)退款记录"为准。
     * 原实现另有"累计已通过退款金额 >= 实付金额"分支：未分摊口径下一行退满全款即误判全部退完，
     * 未退行库存永不回补且无法再退。分摊口径下金额退满必然伴随所有行退完，金额分支只会误判，故移除。
     */
    private boolean isOrderFullyRefunded(Refund refund, Order order) {
        List<OrderItem> items = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, order.getId())
        );
        if (items == null || items.isEmpty()) {
            return false;
        }
        List<OrderItem> nonGiftItems = items.stream()
                .filter(i -> i.getIsGift() == null || i.getIsGift() != 1)
                .collect(Collectors.toList());
        if (nonGiftItems.isEmpty()) {
            return false;
        }
        List<Refund> approvedRefunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                        .eq(Refund::getOrderId, order.getId())
                        .eq(Refund::getStatus, 1)
        );
        if (approvedRefunds == null) {
            approvedRefunds = java.util.Collections.emptyList();
        }
        for (OrderItem item : nonGiftItems) {
            if (item.getId() == null) return false;
            int totalQty = item.getQuantity() != null ? item.getQuantity() : 0;
            int refundedQty = 0;
            for (Refund r : approvedRefunds) {
                if (item.getId().equals(r.getOrderItemId())) {
                    refundedQty += (r.getQuantity() != null && r.getQuantity() > 0)
                            ? r.getQuantity() : totalQty;
                }
            }
            // #16：按数量判定是否全部退完（3 件退 1 件不得置已退款）
            if (refundedQty < totalQty) {
                return false;
            }
        }
        return true;
    }

    /**
     * F-12 修复：当前整单退款之前，订单是否已有其他已通过的行级退款（部分退款）。
     * 排除当前退款单自身（其状态已在本次审核中更新为已通过）。
     */
    private boolean hasPriorApprovedLineRefund(Refund current) {
        List<Refund> approvedRefunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                        .eq(Refund::getOrderId, current.getOrderId())
                        .eq(Refund::getStatus, 1)
        );
        if (approvedRefunds == null) {
            return false;
        }
        for (Refund r : approvedRefunds) {
            if (r.getOrderItemId() != null && !java.util.Objects.equals(r.getId(), current.getId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 审计修复（P1-9）：解析审核拒绝后应还原的订单状态。
     * <p>优先使用申请时写入的 {@code prev_order_status} 快照；历史退款单（列新增前创建）
     * 无快照时，按是否已有物流记录推导：已发货 → 2（已发货），未发货 → 1（待发货）。</p>
     */
    private int resolvePrevOrderStatus(Refund refund, Order order) {
        Integer prev = refund.getPrevOrderStatus();
        if (prev != null) {
            return prev;
        }
        boolean shipped = false;
        if (logisticsMapper != null) {
            try {
                Long cnt = logisticsMapper.selectCount(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<
                                com.pzhu.mall.modules.logistics.entity.Logistics>()
                                .eq(com.pzhu.mall.modules.logistics.entity.Logistics::getOrderId, order.getId()));
                shipped = cnt != null && cnt > 0;
            } catch (Exception e) {
                log.warn("[退款] 推导申请前订单状态失败 orderId={}，按未发货处理", order.getId(), e);
            }
        }
        return shipped ? 2 : 1;
    }

    /**
     * Issue #8：行级退款扣减该行非赠品销量；整单退款排除此前已通过行级退款的行，防止重复扣减。
     * 销量按支付时累加的同一口径（非赠品行 quantity）扣减。
     */
    private void deductSales(Long orderId, Long refundOrderItemId, int refundQty) {
        List<OrderItem> items = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, orderId)
        );
        if (items == null) return;
        for (OrderItem item : items) {
            if (Integer.valueOf(1).equals(item.getIsGift())) continue;
            if (item.getProductId() == null || item.getQuantity() == null || item.getQuantity() <= 0) continue;
            if (refundOrderItemId != null && !refundOrderItemId.equals(item.getId())) continue;
            int qty = refundQty > 0 ? Math.min(refundQty, item.getQuantity()) : item.getQuantity();
            int updated = productMapper.decrementSales(item.getProductId(), qty);
            if (updated == 0) {
                log.warn("[退款] 销量扣减未命中 productId={} qty={}", item.getProductId(), qty);
            }
        }
    }

    private void deductSalesExcludingRefunded(Long orderId, Long currentRefundId) {
        List<OrderItem> items = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, orderId)
        );
        if (items == null) return;
        java.util.Map<Long, Integer> alreadyRefundedQty = approvedLineRefundQtyMap(orderId, items, currentRefundId);
        for (OrderItem item : items) {
            if (Integer.valueOf(1).equals(item.getIsGift())) continue;
            if (item.getProductId() == null || item.getQuantity() == null || item.getQuantity() <= 0) continue;
            int already = item.getId() != null ? alreadyRefundedQty.getOrDefault(item.getId(), 0) : 0;
            int remaining = item.getQuantity() - already;
            if (remaining <= 0) continue;
            int updated = productMapper.decrementSales(item.getProductId(), remaining);
            if (updated == 0) {
                log.warn("[退款] 销量扣减未命中 productId={} qty={}", item.getProductId(), remaining);
            }
        }
    }

    /** #16：各订单行已通过行级退款的累计数量（忽略 currentRefundId；历史无 quantity 按整行数量）。 */
    private java.util.Map<Long, Integer> approvedLineRefundQtyMap(Long orderId, List<OrderItem> items, Long currentRefundId) {
        java.util.Map<Long, Integer> qtyByItem = new java.util.HashMap<>();
        java.util.Map<Long, Integer> itemQty = new java.util.HashMap<>();
        if (items != null) {
            for (OrderItem i : items) {
                if (i.getId() != null) itemQty.put(i.getId(), i.getQuantity() != null ? i.getQuantity() : 0);
            }
        }
        List<Refund> approvedRefunds = refundMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                        .eq(Refund::getOrderId, orderId)
                        .eq(Refund::getStatus, 1)
        );
        if (approvedRefunds != null) {
            for (Refund r : approvedRefunds) {
                if (r.getOrderItemId() == null) continue;
                if (currentRefundId != null && java.util.Objects.equals(r.getId(), currentRefundId)) continue;
                int q = (r.getQuantity() != null && r.getQuantity() > 0)
                        ? r.getQuantity() : itemQty.getOrDefault(r.getOrderItemId(), 0);
                qtyByItem.merge(r.getOrderItemId(), q, Integer::sum);
            }
        }
        return qtyByItem;
    }

    /** #16：按指定数量构造库存回补用明细副本（不修改原实体）。 */
    private OrderItem withQuantity(OrderItem item, int qty) {
        OrderItem copy = new OrderItem();
        copy.setId(item.getId());
        copy.setOrderId(item.getOrderId());
        copy.setProductId(item.getProductId());
        copy.setSkuId(item.getSkuId());
        copy.setIsGift(item.getIsGift());
        copy.setQuantity(qty);
        return copy;
    }

    /**
     * O-01 + RV-01 修复：退款审核通过后恢复库存。
     * <p>支付时已 DB 实扣，此处按订单明细逐行归还 DB 库存（sku/product 原子 UPDATE，事务内，
     * 与订单状态更新原子一致）；Redis 预扣 key 的归还注册 {@code afterCommit}（事务提交后执行）——
     * 事务回滚时 DB 自动回滚、Redis 不误还，与 L2-02 doCancel 的归还口径一致。</p>
     */
    private void restoreStock(Long orderId, Long refundOrderItemId, int refundQty) {
        List<OrderItem> items = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, orderId)
        );
        if (items == null) return;
        List<OrderItem> targets = new ArrayList<>();
        for (OrderItem item : items) {
            if (item.getQuantity() == null || item.getQuantity() <= 0) continue;
            // #16：行级退款仅恢复该订单行本次退款数量（防 3 件退 1 件回补 3 件）
            if (refundOrderItemId != null && !refundOrderItemId.equals(item.getId())) continue;
            int qty = refundQty > 0 ? Math.min(refundQty, item.getQuantity()) : item.getQuantity();
            targets.add(withQuantity(item, qty));
        }
        restoreStockItems(targets);
    }

    /**
     * #16 + F-12：整单退款审核通过时按各行"剩余未退数量"恢复库存，
     * 兼容此前同行的部分数量退款，防止重复回补或漏补剩余件数。
     */
    private void restoreStockExcludingRefunded(Long orderId, Long currentRefundId) {
        List<OrderItem> items = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, orderId)
        );
        if (items == null) return;
        java.util.Map<Long, Integer> alreadyRefundedQty = approvedLineRefundQtyMap(orderId, items, currentRefundId);
        List<OrderItem> targets = new ArrayList<>();
        for (OrderItem item : items) {
            if (item.getQuantity() == null || item.getQuantity() <= 0) continue;
            int already = item.getId() != null ? alreadyRefundedQty.getOrDefault(item.getId(), 0) : 0;
            int remaining = item.getQuantity() - already;
            if (remaining > 0) {
                targets.add(withQuantity(item, remaining));
            }
        }
        restoreStockItems(targets);
    }

    /**
     * 第10批 P1：逐件全退后自动回滚赠品行库存（仅赠品行 isGift=1）。
     */
    private void restoreGiftStock(Long orderId) {
        List<OrderItem> items = orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<OrderItem>()
                        .eq(OrderItem::getOrderId, orderId)
        );
        if (items == null) return;
        List<OrderItem> gifts = new ArrayList<>();
        for (OrderItem item : items) {
            if (item.getQuantity() == null || item.getQuantity() <= 0) continue;
            if (Integer.valueOf(1).equals(item.getIsGift())) {
                gifts.add(item);
            }
        }
        restoreStockItems(gifts);
    }

    private void restoreStockItems(List<OrderItem> targetItems) {
        if (targetItems == null || targetItems.isEmpty()) return;
        List<Object[]> skuRestores = new ArrayList<>();
        List<Object[]> productRestores = new ArrayList<>();
        for (OrderItem item : targetItems) {
            if (item.getQuantity() == null || item.getQuantity() <= 0) continue;
            // F-14 修复：退款回补走快照语义（不带 is_deleted 条件），与支付扣减口径一致——
            // 已软删 SKU/商品的回补必须落账，否则库存账面永久漂移
            if (item.getSkuId() != null) {
                int restored = skuMapper.restoreStockForOrder(item.getSkuId(), item.getQuantity());
                if (restored == 0) {
                    log.warn("[退款] SKU 库存回补未命中（行不存在）skuId={} qty={}", item.getSkuId(), item.getQuantity());
                }
                skuRestores.add(new Object[]{item.getSkuId(), item.getQuantity()});
                // 审计修复（P0-2）：支付时 SKU 项同步扣减了商品主表库存（deductStockUnchecked），
                // 退款必须与支付口径一致地"双还"，否则商品主表库存永久少算
                int productRestored = productMapper.restoreStockForOrder(item.getProductId(), item.getQuantity());
                if (productRestored == 0) {
                    log.warn("[退款] 商品库存回补未命中（行不存在）productId={} qty={}", item.getProductId(), item.getQuantity());
                }
                productRestores.add(new Object[]{item.getProductId(), item.getQuantity()});
            } else {
                int restored = productMapper.restoreStockForOrder(item.getProductId(), item.getQuantity());
                if (restored == 0) {
                    log.warn("[退款] 商品库存回补未命中（行不存在）productId={} qty={}", item.getProductId(), item.getQuantity());
                }
                productRestores.add(new Object[]{item.getProductId(), item.getQuantity()});
            }
        }
        // Redis 预扣 key 归还：事务提交后执行（RV-01，回滚时不误还）
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && (!skuRestores.isEmpty() || !productRestores.isEmpty())) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    // F-04 修复：归还失败落补偿记录由定时任务重试（原实现仅 debug 日志，
                    // key 存在时懒加载不触发，Redis 可售量永久少算）
                    for (Object[] r : skuRestores) {
                        restoreRedisSkuStock((Long) r[0], (Integer) r[1]);
                    }
                    for (Object[] r : productRestores) {
                        restoreRedisProductStock((Long) r[0], (Integer) r[1]);
                    }
                }
            });
        } else {
            // 无活动事务（防御分支）：直接归还（同样仅在 key 已存在时累加，防污染库存上限）
            for (Object[] r : skuRestores) {
                restoreRedisSkuStock((Long) r[0], (Integer) r[1]);
            }
            for (Object[] r : productRestores) {
                restoreRedisProductStock((Long) r[0], (Integer) r[1]);
            }
        }
    }

    private void restoreRedisSkuStock(Long skuId, int quantity) {
        if (stockService != null) {
            stockService.rollbackWithCompensation(skuId, quantity);
            return;
        }
        try {
            restoreRedisStockIfPresent(RedisKeyPrefix.STOCK + ":" + skuId, quantity);
        } catch (Exception e) {
            log.error("[退款] Redis SKU 库存归还失败 skuId={} qty={}（StockService 未注入，无补偿记录）", skuId, quantity, e);
        }
    }

    private void restoreRedisProductStock(Long productId, int quantity) {
        if (stockService != null) {
            stockService.rollbackProductWithCompensation(productId, quantity);
            return;
        }
        try {
            restoreRedisStockIfPresent(RedisKeyPrefix.STOCK + ":product:" + productId, quantity);
        } catch (Exception e) {
            log.error("[退款] Redis 商品库存归还失败 productId={} qty={}（StockService 未注入，无补偿记录）", productId, quantity, e);
        }
    }

    /**
     * 获取当前用户的退款列表。
     * <p>通过当前用户的订单 ID 过滤退款记录，避免用户看到他人退款信息。</p>
     */
    public List<RefundVO> listByUser() {
        Long userId = LoginUserContext.getCurrentUserId();
        // 第6批 P1-5：用户软删订单后其历史退款记录仍应可见，走显式 SQL 查用户全部订单 ID
        List<Long> userOrderIds = orderMapper.selectOrderIdsByUserIdIncludeDeleted(userId);
        if (userOrderIds == null) {
            userOrderIds = java.util.Collections.emptyList();
        }
        if (userOrderIds.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        List<Refund> list = refundMapper.selectList(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Refund>()
                .in(Refund::getOrderId, userOrderIds)
                .orderByDesc(Refund::getCreateTime)
        );
        return list.stream().map(this::toVO).collect(Collectors.toList());
    }

    public RefundVO toVO(Refund r) {
        RefundVO vo = new RefundVO();
        vo.setId(r.getId());
        vo.setOrderId(r.getOrderId());
        vo.setOrderItemId(r.getOrderItemId());
        vo.setType(r.getType());
        vo.setReason(r.getReason());
        vo.setAmount(r.getAmount());
        vo.setQuantity(r.getQuantity());
        vo.setStatus(r.getStatus());
        vo.setHandleRemark(r.getHandleRemark());
        vo.setCreateTime(r.getCreateTime());
        vo.setTypeText(r.getType() != null && r.getType() == 2 ? "退货退款" : "仅退款");

        // #23：商家退款盲审修复——补齐订单号、申请商品快照、数量与订单实付金额
        try {
            com.pzhu.mall.modules.order.entity.Order order = r.getOrderId() == null ? null
                    : orderMapper.selectById(r.getOrderId());
            if (order != null) {
                vo.setOrderNo(order.getOrderNo());
                vo.setOrderPayAmount(order.getPayAmount());
            }
            if (r.getOrderItemId() != null && orderItemMapper != null) {
                com.pzhu.mall.modules.order.entity.OrderItem oi = orderItemMapper.selectById(r.getOrderItemId());
                if (oi != null) {
                    vo.setProductName(oi.getProductNameSnapshot());
                    vo.setProductImage(oi.getProductImageSnapshot());
                    vo.setSpecText(oi.getSpecSnapshot());
                    vo.setOrderItemQuantity(oi.getQuantity());
                }
            } else {
                vo.setProductName("整单退款");
            }
        } catch (Exception e) {
            // 展示信息补全失败不影响退款主数据返回
            log.debug("[退款] toVO 补充展示信息失败 refundId={}", r.getId(), e);
        }
        return vo;
    }
}
