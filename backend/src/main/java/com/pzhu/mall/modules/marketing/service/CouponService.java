package com.pzhu.mall.modules.marketing.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.marketing.entity.Coupon;
import com.pzhu.mall.modules.marketing.entity.UserCoupon;
import com.pzhu.mall.modules.marketing.mapper.CouponMapper;
import com.pzhu.mall.modules.marketing.mapper.UserCouponMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 优惠券服务。
 */
@Service
public class CouponService {

    private static final Logger log = LoggerFactory.getLogger(CouponService.class);

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    @Resource
    private CouponMapper couponMapper;

    @Resource
    private UserCouponMapper userCouponMapper;

    @Resource
    private UserMapper userMapper;

    @Resource
    private OrderMapper orderMapper;

    @Resource
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;

    /** 新人券注册时间窗口（天），可由 mall.coupon.newcomer-days 覆盖 */
    @Value("${mall.coupon.newcomer-days:30}")
    private int newcomerDays = 30;

    /**
     * 新人券（type=1）资格：注册 30 天内，或无已支付历史订单（口径 #6-3A）。
     */
    private boolean isNewcomerEligible(Long userId) {
        if (userId == null) return false;
        User user = userMapper.selectById(userId);
        if (user == null) return false;
        LocalDateTime now = LocalDateTime.now();
        if (user.getCreateTime() != null
                && !user.getCreateTime().isBefore(now.minusDays(newcomerDays))) {
            return true;
        }
        // #30 #10：已支付历史含全额退款(status=7)，防全退后再次领取新人券
        Long paidOrders = orderMapper.selectCount(
                new LambdaQueryWrapper<Order>()
                        .eq(Order::getUserId, userId)
                        .in(Order::getStatus, 1, 2, 4, 6, 7)
        );
        return paidOrders == null || paidOrders == 0;
    }

    /**
     * 用户领取优惠券。
     *
     * <p>乐观更新防超发：{@code UPDATE coupon SET received_count = received_count + 1
     * WHERE id=? AND received_count < stock}。
     */
    @Transactional(rollbackFor = Exception.class)
    public Long receive(Long userId, Long couponId) {
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null || coupon.getIsDeleted() == 1) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (coupon.getValidTo() == null || LocalDateTime.now().isAfter(coupon.getValidTo())) {
            throw new BusinessException(ErrorCode.COUPON_EXPIRED);
        }
        // M-08 修复：校验领取开始时间（validFrom 为 null 视为不限制，兼容历史数据）
        if (coupon.getValidFrom() != null && LocalDateTime.now().isBefore(coupon.getValidFrom())) {
            throw new BusinessException(ErrorCode.COUPON_NOT_STARTED);
        }
        if (coupon.getReceivedCount() >= coupon.getStock()) {
            throw new BusinessException(ErrorCode.COUPON_SOLD_OUT);
        }
        // 新人券资格校验（type=1）：注册窗口外且已有已支付订单的用户不可领取
        if (coupon.getType() != null && coupon.getType() == 1 && !isNewcomerEligible(userId)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "新人券仅限注册 " + newcomerDays + " 天内或无历史订单的新用户领取");
        }
        // M-03 修复：每人限领 1 张（与 listAvailable"已领排除"口径一致）。
        // 原实现仅靠列表接口排除已领，receive 接口可被直接调用重复领取，此处后端兜底校验
        Long alreadyCount = userCouponMapper.selectCount(
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .eq(UserCoupon::getCouponId, couponId)
        );
        if (alreadyCount != null && alreadyCount > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "每人限领 1 张，请勿重复领取");
        }

        // 原子更新防超发：单条 UPDATE 同时完成累加与库存条件判断，WHERE received_count < stock
        // 保证并发领取时不会超发，也不会因 CAS 失败把正常领取误报为已抢光
        int updated = couponMapper.update(null,
                new LambdaUpdateWrapper<Coupon>()
                        .setSql("received_count = received_count + 1")
                        .eq(Coupon::getId, couponId)
                        .eq(Coupon::getIsDeleted, 0)
                        .apply("received_count < stock")
        );
        if (updated == 0) {
            throw new BusinessException(ErrorCode.COUPON_SOLD_OUT);
        }

        UserCoupon uc = new UserCoupon();
        uc.setUserId(userId);
        uc.setCouponId(couponId);
        uc.setStatus(0);
        uc.setCreateTime(LocalDateTime.now());
        try {
            userCouponMapper.insert(uc);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // 审计修复（P0-10）：上方"先查后插"是 TOCTOU，并发请求可同时通过校验超领。
            // 唯一索引 uk_user_coupon(user_id, coupon_id) 兜底；抛出业务异常使事务回滚 received_count。
            throw new BusinessException(ErrorCode.PARAM_ERROR, "每人限领 1 张，请勿重复领取");
        }
        log.info("[优惠券] 用户={} 领取优惠券={} 成功 userCouponId={}", userId, couponId, uc.getId());
        return uc.getId();
    }

    /**
     * 计算优惠券抵扣金额。
     *
     * <p>按 discount_rule JSON 解析，支持两种模式：
     * <ul>
     *   <li>满减：{@code {"threshold":100,"discount":20}} —— 满 100 减 20</li>
     *   <li>折扣（M-09 修复新增）：{@code {"threshold":100,"rate":0.8}} —— 满 100 打八折，
     *       rate 口径与促销 discountPercent 一致（0.8 = 八折），抵扣额 = 商品金额 × (1 - rate)</li>
     * </ul>
     */
    public BigDecimal calculateDiscount(Long couponId, BigDecimal goodsAmount) {
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null || coupon.getIsDeleted() == 1) {
            return BigDecimal.ZERO;
        }
        if (coupon.getValidTo() == null || LocalDateTime.now().isAfter(coupon.getValidTo())) {
            return BigDecimal.ZERO;
        }
        return parseAndCalc(coupon.getDiscountRule(), goodsAmount, "couponId=" + couponId);
    }

    /**
     * 计算优惠券抵扣金额（传入 discountRule JSON 字符串，避免重复查库）。
     */
    public BigDecimal calculateDiscount(String discountRule, BigDecimal goodsAmount) {
        return parseAndCalc(discountRule, goodsAmount, "rule=" + discountRule);
    }

    /**
     * M-09 修复：统一的 discount_rule 解析入口，同时支持满减（discount）与折扣率（rate）两种规则，
     * 消除原先两个重载各自复制一份解析逻辑的问题。规则同时含 discount 与 rate 时优先按满减处理。
     *
     * <p>审计修复（P1-12）：不再用 {@code intValue()} 截断小数（满减面额 19.9 会被截成 19）；
     * {@code discount <= 0} 视为非法规则（负折扣会反向抬高应付金额）；抵扣额统一不得超过参与金额。</p>
     *
     * @param ruleJson    discount_rule JSON 字符串
     * @param goodsAmount 参与优惠的商品金额
     * @param logTag      日志标签（定位问题用）
     */
    private BigDecimal parseAndCalc(String ruleJson, BigDecimal goodsAmount, String logTag) {
        if (ruleJson == null || ruleJson.isEmpty()) {
            return BigDecimal.ZERO;
        }
        if (goodsAmount == null || goodsAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        try {
            java.util.Map<String, Object> rule = MAPPER.readValue(ruleJson, java.util.Map.class);
            BigDecimal threshold = toDecimal(rule.get("threshold"));
            if (goodsAmount.compareTo(threshold) < 0) {
                return BigDecimal.ZERO;
            }
            BigDecimal discount;
            if (rule.containsKey("discount")) {
                // 满减模式：{"threshold":100,"discount":20}
                discount = toDecimal(rule.get("discount"));
                if (discount.compareTo(BigDecimal.ZERO) <= 0) {
                    log.warn("[优惠券] 满减面额异常 {} discount={}", logTag, discount);
                    return BigDecimal.ZERO;
                }
            } else if (rule.containsKey("rate")) {
                // M-09 修复：折扣率模式：{"threshold":100,"rate":0.8}，rate 为 0~1 的折扣比例
                BigDecimal rate = toDecimal(rule.get("rate"));
                if (rate.compareTo(BigDecimal.ZERO) <= 0 || rate.compareTo(BigDecimal.ONE) >= 0) {
                    log.warn("[优惠券] 折扣率异常 {} rate={}", logTag, rate);
                    return BigDecimal.ZERO;
                }
                discount = goodsAmount.multiply(BigDecimal.ONE.subtract(rate))
                        .setScale(2, java.math.RoundingMode.HALF_UP);
            } else {
                return BigDecimal.ZERO;
            }
            // 抵扣不得超过参与金额，防止满减面额超过品类小计时侵蚀运费/其他商品金额
            if (discount.compareTo(goodsAmount) > 0) {
                discount = goodsAmount;
            }
            // 第10批 P1：出口金额统一两位小数 HALF_UP
            return discount.setScale(2, java.math.RoundingMode.HALF_UP);
        } catch (com.fasterxml.jackson.core.JsonProcessingException | ClassCastException e) {
            log.warn("[优惠券] 解析 discount_rule 失败 {}", logTag, e);
        }
        return BigDecimal.ZERO;
    }

    /**
     * 审计修复（P1-12）：JSON 数值安全转 BigDecimal（不截断小数），非法值返回 0。
     */
    private static BigDecimal toDecimal(Object v) {
        if (v == null) {
            return BigDecimal.ZERO;
        }
        if (v instanceof BigDecimal bd) {
            return bd;
        }
        if (v instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        try {
            return new BigDecimal(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    /**
     * 计算优惠券抵扣金额（通过 UserCoupon ID 查询关联的 Coupon 模板）。
     *
     * <p>与 {@link #calculateDiscount(Long, BigDecimal)} 的区别在于
     * 此方法先通过 UserCoupon 记录找到对应的 Coupon 模板。
     *
     * <p>M-02 修复：使用前校验适用范围——归属、状态（未使用）、有效期、
     * 店铺券（type=4）须匹配下单店铺 shopId、品类券（type=3）须匹配分组内商品品类。
     * 校验不通过返回 0（不抵扣、不阻断下单），避免跨店/跨品类错误折扣。
     *
     * @param userCouponId UserCoupon 记录 ID
     * @param goodsAmount  参与优惠的商品金额
     * @param userId       当前用户 ID（归属校验）
     * @param shopId       下单店铺 ID（店铺券校验，null 时不校验）
     * @param categoryIds  分组内商品品类 ID 列表（品类券校验，null 时不校验）
     */
    public BigDecimal calculateDiscountByUserCoupon(Long userCouponId, BigDecimal goodsAmount,
                                                    Long userId, Long shopId, List<Long> categoryIds) {
        return calculateDiscountByUserCoupon(userCouponId, goodsAmount, userId, shopId, categoryIds, null);
    }

    /**
     * 计算优惠券抵扣金额（支持按品类小计计价）。
     *
     * @param categoryAmounts 分组内各品类商品小计（categoryId -> amount）；
     *                        品类券（type=3）仅按命中品类的金额计算门槛与折扣，null 时退回整组金额
     */
    public BigDecimal calculateDiscountByUserCoupon(Long userCouponId, BigDecimal goodsAmount,
                                                    Long userId, Long shopId, List<Long> categoryIds,
                                                    java.util.Map<Long, BigDecimal> categoryAmounts) {
        UserCoupon uc = userCouponMapper.selectById(userCouponId);
        if (uc == null) return BigDecimal.ZERO;
        // M-02 修复①：归属校验
        if (userId != null && (uc.getUserId() == null || !uc.getUserId().equals(userId))) {
            return BigDecimal.ZERO;
        }
        // M-02 修复②：状态校验（仅未使用）
        if (uc.getStatus() == null || uc.getStatus() != 0) {
            return BigDecimal.ZERO;
        }
        Coupon coupon = couponMapper.selectById(uc.getCouponId());
        if (coupon == null || coupon.getIsDeleted() == 1) {
            return BigDecimal.ZERO;
        }
        // M-02 修复③：有效期校验
        LocalDateTime now = LocalDateTime.now();
        if (coupon.getValidTo() == null || now.isAfter(coupon.getValidTo())
                || (coupon.getValidFrom() != null && now.isBefore(coupon.getValidFrom()))) {
            return BigDecimal.ZERO;
        }
        // M-02 修复④：店铺券（type=4）须有下单店铺且匹配店铺 ID（缺失 shopId 一律不适用）
        if (coupon.getType() != null && coupon.getType() == 4) {
            if (shopId == null || coupon.getShopId() == null || !coupon.getShopId().equals(shopId)) {
                log.warn("[优惠券] 店铺券不适用当前店铺 userCouponId={} couponShopId={} orderShopId={}", userCouponId, coupon.getShopId(), shopId);
                return BigDecimal.ZERO;
            }
        }
        // M-02 修复⑤：品类券（type=3）须有适用品类且分组内命中；仅按命中品类小计计算门槛与折扣，
        // 防止用其他品类商品凑单 / 抬高整组金额套取品类券优惠
        BigDecimal targetAmount = goodsAmount;
        if (coupon.getType() != null && coupon.getType() == 3) {
            // 第7批 P2-6：品类券若配置了店铺范围，须同时命中当前下单店铺
            if (coupon.getShopId() != null
                    && (shopId == null || !coupon.getShopId().equals(shopId))) {
                log.warn("[优惠券] 品类券不适用当前店铺 userCouponId={} couponShopId={} orderShopId={}",
                        userCouponId, coupon.getShopId(), shopId);
                return BigDecimal.ZERO;
            }
            Long ruleCategoryId = parseCategoryId(coupon.getDiscountRule());
            if (ruleCategoryId == null || categoryIds == null || !categoryIds.contains(ruleCategoryId)) {
                log.warn("[优惠券] 品类券不适用当前品类 userCouponId={} ruleCategoryId={} orderCategories={}", userCouponId, ruleCategoryId, categoryIds);
                return BigDecimal.ZERO;
            }
            if (categoryAmounts != null) {
                BigDecimal catAmount = categoryAmounts.get(ruleCategoryId);
                if (catAmount == null || catAmount.compareTo(BigDecimal.ZERO) <= 0) {
                    return BigDecimal.ZERO;
                }
                targetAmount = catAmount;
            }
        }
        BigDecimal discount = parseAndCalc(coupon.getDiscountRule(), targetAmount, "userCouponId=" + userCouponId);
        // 抵扣金额不得超过参与计算的金额，防止满减面额超过品类小计时侵蚀运费/其他商品金额
        if (discount.compareTo(targetAmount) > 0) {
            discount = targetAmount;
        }
        return discount;
    }

    /**
     * 兼容旧调用：不校验适用范围（仅保留归属查询语义，建议使用带校验的新重载）。
     */
    public BigDecimal calculateDiscountByUserCoupon(Long userCouponId, BigDecimal goodsAmount) {
        return calculateDiscountByUserCoupon(userCouponId, goodsAmount, null, null, null);
    }

    /**
     * M-02 修复：解析品类券 discount_rule 内嵌的 categoryId。
     */
    private Long parseCategoryId(String ruleJson) {
        if (ruleJson == null || ruleJson.isEmpty()) return null;
        try {
            java.util.Map<String, Object> rule = MAPPER.readValue(ruleJson, java.util.Map.class);
            // 第10批 P0：兼容 Number 与非空数字字符串（雪花 ID 字符串化后不再强转 Number 失败）
            // 第11批 P2：拒绝负数、小数截断及非规范数字字符串
            Object v = rule.get("categoryId");
            if (v == null) return null;
            if (v instanceof Number n) {
                if (n instanceof java.math.BigDecimal bd) {
                    if (bd.stripTrailingZeros().scale() > 0 || bd.compareTo(java.math.BigDecimal.ONE) < 0) {
                        return null;
                    }
                    return bd.longValueExact();
                }
                if (n instanceof Double || n instanceof Float) {
                    double d = n.doubleValue();
                    if (!Double.isFinite(d)) {
                        return null;
                    }
                    // 用 BigDecimal 判断整数性，避免浮点相等比较（FE_FLOATING_POINT_EQUALITY）
                    java.math.BigDecimal bd = java.math.BigDecimal.valueOf(d);
                    if (bd.stripTrailingZeros().scale() > 0
                            || bd.compareTo(java.math.BigDecimal.ONE) < 0
                            || bd.compareTo(java.math.BigDecimal.valueOf(Long.MAX_VALUE)) > 0) {
                        return null;
                    }
                    return bd.longValueExact();
                }
                long lv = n.longValue();
                return lv > 0 ? lv : null;
            }
            String s = String.valueOf(v).trim();
            if (!s.matches("^[1-9]\\d{0,18}$")) {
                return null;
            }
            return Long.valueOf(s);
        } catch (Exception e) {
            log.warn("[优惠券] 解析品类券 categoryId 失败 rule={}", ruleJson, e);
            return null;
        }
    }

    /**
     * 标记优惠券已使用（校验归属）。
     *
     * @param userCouponId UserCoupon 记录 ID
     * @param orderId      关联订单 ID
     * @param userId       当前用户 ID（用于归属校验）
     */
    @Transactional(rollbackFor = Exception.class)
    public void markUsed(Long userCouponId, Long orderId, Long userId) {
        // 先查询 UserCoupon 记录，校验归属
        UserCoupon uc = userCouponMapper.selectById(userCouponId);
        if (uc == null) {
            throw new BusinessException(ErrorCode.COUPON_UNAVAILABLE);
        }
        if (!uc.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.COUPON_UNAVAILABLE);
        }

        // 原子性标记已使用
        UserCoupon update = new UserCoupon();
        update.setStatus(1);
        update.setUseTime(LocalDateTime.now());
        update.setRelatedOrderId(orderId);
        LambdaUpdateWrapper<UserCoupon> uw = new LambdaUpdateWrapper<>();
        uw.eq(UserCoupon::getId, userCouponId)
          .eq(UserCoupon::getStatus, 0);
        // H-08 修复：检查 UPDATE 影响行数，行数为 0 说明优惠券已被使用（并发重复核销），
        // 抛出异常使订单事务回滚，防止一张优惠券被重复使用
        int updated = userCouponMapper.update(update, uw);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.COUPON_UNAVAILABLE);
        }
    }

    /**
     * 用户可用优惠券列表（按状态过滤）。
     */
    public List<UserCoupon> listUserCoupons(Long userId, Integer status) {
        LambdaQueryWrapper<UserCoupon> qw = new LambdaQueryWrapper<>();
        qw.eq(UserCoupon::getUserId, userId);
        if (status != null) {
            qw.eq(UserCoupon::getStatus, status);
        }
        qw.orderByDesc(UserCoupon::getCreateTime);
        return userCouponMapper.selectList(qw);
    }

    /**
     * 当前用户可领取的优惠券列表（排除已领取、已过期、已下线）。
     */
    public List<Coupon> listAvailable(Long userId) {
        LocalDateTime now = LocalDateTime.now();
        // 查询所有有效优惠券模板
        LambdaQueryWrapper<Coupon> qw = new LambdaQueryWrapper<>();
        qw.eq(Coupon::getIsDeleted, 0)
          .gt(Coupon::getValidTo, now)
          // 审计修复（P1-12）：未到领取开始时间的券不得出现在"可领取"列表
          // （与 receive() 的 COUPON_NOT_STARTED 校验口径一致；validFrom 为 null 视为不限制）
          .and(w -> w.isNull(Coupon::getValidFrom).or().le(Coupon::getValidFrom, now))
          .apply("stock > received_count")
          .orderByDesc(Coupon::getCreateTime);
        List<Coupon> all = couponMapper.selectList(qw);

        // 排除用户已领取的
        List<UserCoupon> received = userCouponMapper.selectList(
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
        );
        java.util.Set<Long> receivedIds = received.stream()
                .map(UserCoupon::getCouponId)
                .collect(java.util.stream.Collectors.toSet());

        // 不满足新人资格的用户直接隐藏新人券，避免点击后才报错
        boolean newcomerEligible = isNewcomerEligible(userId);

        return all.stream()
                .filter(c -> !receivedIds.contains(c.getId()))
                .filter(c -> newcomerEligible || c.getType() == null || c.getType() != 1)
                .toList();
    }

    /**
     * 所有优惠券列表（管理端）。
     */
    public List<Coupon> listAll() {
        return couponMapper.selectList(null);
    }

    /**
     * 创建优惠券（管理端）。
     * <p>M-06 修复：入参校验（名称/类型/库存/有效期/discount_rule JSON 合法性）。</p>
     */
    public void create(Coupon coupon) {
        validateCoupon(coupon);
        coupon.setReceivedCount(0);
        coupon.setIsDeleted(0);
        couponMapper.insert(coupon);
        log.info("[优惠券] 管理员创建优惠券 name={} type={}", coupon.getName(), coupon.getType());
    }

    /**
     * 更新优惠券（管理端）。
     * <p>M-06 修复：同 create 校验（部分更新场景仅校验非 null 字段）。</p>
     */
    public void update(Coupon coupon) {
        validateCoupon(coupon);
        if (coupon.getId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券ID不能为空");
        }
        Coupon existing = couponMapper.selectById(coupon.getId());
        if (existing == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "优惠券不存在");
        }
        if (coupon.getStock() != null && existing.getReceivedCount() != null
                && coupon.getStock() < existing.getReceivedCount()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "优惠券库存不能小于已领取数量 " + existing.getReceivedCount());
        }
        // #25 L-10：已领取券禁止修改权益内容；规则按 JSON 规范化后比较（键顺序/空白/数值尾零不影响）
        if (existing.getReceivedCount() != null && existing.getReceivedCount() > 0) {
            boolean ruleChanged = !sameDiscountRule(existing.getDiscountRule(), coupon.getDiscountRule())
                    || !java.util.Objects.equals(existing.getType(), coupon.getType())
                    || !java.util.Objects.equals(existing.getShopId(), coupon.getShopId())
                    || !java.util.Objects.equals(existing.getValidFrom(), coupon.getValidFrom())
                    || !java.util.Objects.equals(existing.getValidTo(), coupon.getValidTo());
            if (ruleChanged) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "优惠券已被领取，不允许修改规则、类型、适用店铺或有效期");
            }
        }
        couponMapper.updateById(coupon);
        log.info("[优惠券] 管理员更新优惠券 id={}", coupon.getId());
    }

    /**
     * M-06 修复：管理端券入参校验（创建必填，更新按非 null 字段校验）。
     */
    private void validateCoupon(Coupon coupon) {
        if (coupon == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券信息不能为空");
        }
        if (coupon.getName() == null || coupon.getName().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券名称不能为空");
        }
        if (coupon.getName().length() > 50) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券名称过长（≤50）");
        }
        if (coupon.getType() == null || (coupon.getType() < 1 || coupon.getType() > 4)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券类型仅支持 1=新人/2=满减/3=品类/4=店铺");
        }
        if (coupon.getStock() != null && coupon.getStock() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "库存不能为负数");
        }
        // 审计修复（P1-12）：有效期与规则必填——validTo 为空时 receive() 的过期校验会 NPE，
        // discountRule 为空则券永不产生抵扣
        if (coupon.getValidFrom() == null || coupon.getValidTo() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券有效期开始/结束时间不能为空");
        }
        if (!coupon.getValidTo().isAfter(coupon.getValidFrom())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "有效期结束时间必须晚于开始时间");
        }
        if (coupon.getDiscountRule() == null || coupon.getDiscountRule().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠规则 discount_rule 不能为空");
        }
        com.fasterxml.jackson.databind.JsonNode ruleNode;
        try {
            ruleNode = MAPPER.readTree(coupon.getDiscountRule());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠规则 discount_rule 必须是合法 JSON");
        }
        if (ruleNode == null || !ruleNode.isObject()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠规则 discount_rule 必须是 JSON 对象");
        }
        // 第10批 P1：满减/折扣率数值范围校验（禁止 discount<=0、rate 不在 (0,1)）
        boolean hasDiscount = ruleNode.has("discount");
        boolean hasRate = ruleNode.has("rate");
        if (!hasDiscount && !hasRate) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠规则需包含 discount 或 rate");
        }
        if (hasDiscount && hasRate) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠规则 discount 与 rate 不能同时配置");
        }
        // #25 L-1：threshold 必填（无门槛填 0）
        if (!ruleNode.has("threshold")) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠规则必须包含门槛 threshold");
        }
        BigDecimal threshold = ruleNumber(ruleNode.get("threshold"));
        // #32：threshold 非数字/null 时 ruleNumber 返回 null，必须显式拒绝，避免后续 compareTo NPE
        if (threshold == null || threshold.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "门槛 threshold 必须为非负数字");
        }
        requireMaxTwoDecimals(threshold, "门槛 threshold");
        if (hasDiscount) {
            BigDecimal discount = ruleNumber(ruleNode.get("discount"));
            if (discount == null || discount.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "满减面额 discount 必须大于 0");
            }
            requireMaxTwoDecimals(discount, "满减面额 discount");
            if (threshold.compareTo(BigDecimal.ZERO) > 0 && discount.compareTo(threshold) >= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "满减面额 discount 必须小于门槛 threshold");
            }
        }
        if (hasRate) {
            BigDecimal rate = ruleNumber(ruleNode.get("rate"));
            if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0
                    || rate.compareTo(BigDecimal.ONE) >= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "折扣率 rate 必须在 0 到 1 之间");
            }
            requireMaxTwoDecimals(rate, "折扣率 rate");
        }
        if (coupon.getType() == 4 && coupon.getShopId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "店铺券必须指定适用店铺 shopId");
        }
        if (coupon.getType() == 4 && shopMapper != null) {
            var shop = shopMapper.selectById(coupon.getShopId());
            if (shop == null || Integer.valueOf(1).equals(shop.getIsDeleted())
                    || !Integer.valueOf(1).equals(shop.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券适用店铺不存在或已停业");
            }
        }
        if (coupon.getType() == 3 && parseCategoryId(coupon.getDiscountRule()) == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "品类券必须指定合法的分类 categoryId");
        }
    }

    private static BigDecimal ruleNumber(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) return null;
        try {
            return new BigDecimal(node.asText().trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static void requireMaxTwoDecimals(BigDecimal value, String label) {
        if (value != null && value.stripTrailingZeros().scale() > 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "最多保留两位小数");
        }
    }

    /** #25 L-10：优惠券规则规范化比较（忽略键顺序、空白、数值等价表示如 100 / 100.00）。 */
    private static boolean sameDiscountRule(String left, String right) {
        if (java.util.Objects.equals(left, right)) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        try {
            return canonicalJson(MAPPER.readTree(left)).equals(canonicalJson(MAPPER.readTree(right)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return false;
        }
    }

    private static com.fasterxml.jackson.databind.JsonNode canonicalJson(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull()) {
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        if (node.isObject()) {
            com.fasterxml.jackson.databind.node.ObjectNode out =
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            java.util.List<String> names = new java.util.ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            java.util.Collections.sort(names);
            for (String name : names) {
                out.set(name, canonicalJson(node.get(name)));
            }
            return out;
        }
        if (node.isArray()) {
            com.fasterxml.jackson.databind.node.ArrayNode out =
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            for (com.fasterxml.jackson.databind.JsonNode child : node) {
                out.add(canonicalJson(child));
            }
            return out;
        }
        if (node.isNumber()) {
            BigDecimal normalized = node.decimalValue().stripTrailingZeros();
            if (normalized.compareTo(BigDecimal.ZERO) == 0) {
                normalized = BigDecimal.ZERO;
            }
            return com.fasterxml.jackson.databind.node.DecimalNode.valueOf(normalized);
        }
        if (node.isTextual()) {
            return com.fasterxml.jackson.databind.node.TextNode.valueOf(node.asText().trim());
        }
        return node;
    }

    /**
     * 提前下线优惠券（stock 置为 received_count，使其不可再被领取）。
     *
     * <p>审计修复（P1-12）：原实现"读-改-写"（selectById → setStock → updateById）在并发领取下
     * 会把刚被领取的库存覆盖回旧值（多出可领额度）。改为单条原子 SQL {@code SET stock = received_count}。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void offline(Long couponId) {
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        int updated = couponMapper.update(null,
                new LambdaUpdateWrapper<Coupon>()
                        .setSql("stock = received_count")
                        .eq(Coupon::getId, couponId)
                        .eq(Coupon::getIsDeleted, 0)
        );
        if (updated == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "优惠券不存在或已删除");
        }
        log.info("[优惠券] 管理员下线优惠券 id={}", couponId);
    }

    /**
     * 删除优惠券（软删除）。
     */
    public void delete(Long couponId) {
        // 审计修复（第6批 P0-1）：isDeleted 为 MP @TableLogic 字段，setIsDeleted(1)+updateById 会被
        // 逻辑删除插件忽略 SET 并追加 AND is_deleted=0，导致 SQL 异常/静默失效；统一走 deleteById
        couponMapper.deleteById(couponId);
        log.info("[优惠券] 管理员删除优惠券 id={}", couponId);
    }

    /**
     * 释放优惠券（订单取消时调用）。
     *
     * <p>审计修复（P1-12）：释放时若券模板已过 {@code valid_to}，直接置为"已过期(2)"而非"未使用(0)"，
     * 否则用户会看到一张"可用"却无法下单的券（calculateDiscount 会因有效期返回 0 抵扣）。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void releaseByOrderId(Long orderId) {
        LambdaUpdateWrapper<UserCoupon> uw = new LambdaUpdateWrapper<>();
        uw.eq(UserCoupon::getRelatedOrderId, orderId)
          .eq(UserCoupon::getStatus, 1)
          .setSql("status = CASE WHEN EXISTS (SELECT 1 FROM coupon c WHERE c.id = user_coupon.coupon_id "
                  + "AND c.valid_to IS NOT NULL AND c.valid_to < NOW()) THEN 2 ELSE 0 END")
          .set(UserCoupon::getUseTime, null)
          .set(UserCoupon::getRelatedOrderId, null);
        userCouponMapper.update(null, uw);
        log.info("[优惠券] 订单={} 取消，释放关联优惠券（已过有效期者置为已过期）", orderId);
    }

    /**
     * 审计修复（P1-12）：批量把已过 {@code valid_to} 的未使用用户券置为"已过期(2)"。
     *
     * <p>定时任务每日 03:30 执行；消费者端"我的优惠券"列表读取前也会懒调用一次，
     * 保证任意时刻看到的券状态与有效期一致。单条原子 SQL，无读-改-写竞态。</p>
     *
     * @return 受影响行数
     */
    @org.springframework.scheduling.annotation.Scheduled(cron = "0 30 3 * * ?")
    public int expireUserCoupons() {
        return expireUserCoupons(null);
    }

    /**
     * 仅对指定用户执行懒过期（消费者端列表读取前调用，避免全表扫描/误更新他人数据）。
     */
    public int expireUserCoupons(Long userId) {
        LambdaUpdateWrapper<UserCoupon> wrapper = new LambdaUpdateWrapper<UserCoupon>()
                .setSql("status = 2")
                .eq(UserCoupon::getStatus, 0)
                .exists("SELECT 1 FROM coupon c WHERE c.id = user_coupon.coupon_id "
                        + "AND c.valid_to IS NOT NULL AND c.valid_to < NOW()");
        if (userId != null) {
            wrapper.eq(UserCoupon::getUserId, userId);
        }
        int updated = userCouponMapper.update(null, wrapper);
        if (updated > 0) {
            log.info("[优惠券] 过期处理：{} 张未使用券置为已过期 userId={}", updated, userId);
        }
        return updated;
    }

    /**
     * 根据 ID 查询优惠券。
     */
    public Coupon getById(Long couponId) {
        return couponMapper.selectById(couponId);
    }
}
