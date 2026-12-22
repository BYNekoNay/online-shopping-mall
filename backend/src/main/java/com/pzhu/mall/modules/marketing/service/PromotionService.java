package com.pzhu.mall.modules.marketing.service;

import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.marketing.entity.Promotion;
import com.pzhu.mall.modules.marketing.mapper.PromotionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 促销活动服务。
 */
@Service
public class PromotionService {

    private static final Logger log = LoggerFactory.getLogger(PromotionService.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper OBJECT_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    @Resource
    private PromotionMapper promotionMapper;

    @Resource
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;

    /**
     * 计算店铺促销折扣金额（#14：同一店铺的限时折扣/满减/组合套餐互斥，全局仅取优惠金额最大的一项；
     * 满赠 type=3 无金额减免，由 matchGift 独立判定，可与价格优惠同时享受）。
     * 门槛与折扣基数均为优惠前商品金额（goodsAmount），与运费/优惠券门槛保持同一口径。
     */
    public BigDecimal calculateDiscount(Long shopId, BigDecimal goodsAmount) {
        List<Promotion> promotions = matchActive(shopId);
        BigDecimal maxDiscount = BigDecimal.ZERO;
        for (Promotion p : promotions) {
            BigDecimal discount = calculateSingleDiscount(p, goodsAmount);
            if (discount != null && discount.compareTo(maxDiscount) > 0) {
                maxDiscount = discount;
            }
        }
        return maxDiscount;
    }

    /**
     * 根据促销类型计算单条促销的折扣金额。
     *
     * <p>审计修复（P1-12）：统一保留 2 位小数（HALF_UP）并钳制到 [0, goodsAmount]——
     * 此前折扣可能带 3 位以上小数（穿透到订单金额）或超过商品金额（侵蚀运费/其他分组金额）；
     * 组合套餐价必须为正；满减门槛/减免额不再 intValue() 截断小数。</p>
     */
    BigDecimal calculateSingleDiscount(Promotion p, BigDecimal goodsAmount) {
        if (p.getType() == null || p.getRuleJson() == null || p.getRuleJson().isEmpty()) {
            return BigDecimal.ZERO;
        }
        if (goodsAmount == null || goodsAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal discount;
        try {
            java.util.Map<String, Object> rule = OBJECT_MAPPER.readValue(p.getRuleJson(), java.util.Map.class);
            discount = switch (p.getType()) {
                case 1 -> { // 限时折扣：ruleJson={"discountPercent":0.8}
                    double percent;
                    try {
                        Object pctObj = rule.getOrDefault("discountPercent", 1.0);
                        percent = pctObj instanceof Number n ? n.doubleValue()
                                : Double.parseDouble(String.valueOf(pctObj).trim());
                    } catch (NumberFormatException ex) {
                        log.warn("[促销] 折扣比例格式异常 promotionId={} value={}", p.getId(), rule.get("discountPercent"));
                        yield BigDecimal.ZERO;
                    }
                    // M10 修复：校验折扣比例范围（0.01~0.99），防止异常配置
                    if (percent <= 0.0 || percent >= 1.0) {
                        log.warn("[促销] 折扣比例异常 promotionId={} discountPercent={}", p.getId(), percent);
                        yield BigDecimal.ZERO;
                    }
                    BigDecimal pct = BigDecimal.valueOf(percent);
                    yield goodsAmount.multiply(BigDecimal.ONE.subtract(pct));
                }
                case 2 -> { // 满减：ruleJson={"threshold":100,"reduce":20}
                    BigDecimal threshold = toDecimal(rule.get("threshold"));
                    BigDecimal reduce = toDecimal(rule.get("reduce"));
                    if (reduce.compareTo(BigDecimal.ZERO) <= 0) {
                        log.warn("[促销] 满减金额异常 promotionId={} reduce={}", p.getId(), reduce);
                        yield BigDecimal.ZERO;
                    }
                    if (goodsAmount.compareTo(threshold) >= 0) {
                        yield reduce;
                    }
                    yield BigDecimal.ZERO;
                }
                /*
                 * 满赠(type=3)无金额减免，仅返回是否达到门槛；
                 * #14：组合套餐(type=4)原实现无商品绑定，任意金额都会被封顶为套餐价，已下线，
                 * 保留类型枚举仅为兼容历史数据，计算恒返回 0。
                 */
                case 3, 4 -> BigDecimal.ZERO;
                default -> BigDecimal.ZERO;
            };
        } catch (com.fasterxml.jackson.core.JsonProcessingException | ClassCastException e) {
            log.warn("[促销] 解析 rule_json 失败 promotionId={} rule={}", p.getId(), p.getRuleJson(), e);
            return BigDecimal.ZERO;
        }
        if (discount == null) {
            return BigDecimal.ZERO;
        }
        // 统一保留 2 位小数并钳制到 [0, goodsAmount]
        discount = discount.setScale(2, java.math.RoundingMode.HALF_UP);
        if (discount.compareTo(BigDecimal.ZERO) < 0) {
            discount = BigDecimal.ZERO;
        }
        if (discount.compareTo(goodsAmount) > 0) {
            discount = goodsAmount.setScale(2, java.math.RoundingMode.DOWN);
        }
        return discount;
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
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    /**
     * 查询店铺当前生效的促销活动。
     */
    public List<Promotion> listActiveByShop(Long shopId) {
        LocalDateTime now = LocalDateTime.now();
        return promotionMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Promotion>()
                        .eq(Promotion::getStatus, 1)
                        .eq(Promotion::getIsDeleted, 0) // H-12 修复：排除已软删除的促销，避免其仍被应用到订单
                        .eq(Promotion::getScope, "SHOP")
                        .eq(Promotion::getScopeId, shopId)
                        .le(Promotion::getStartTime, now)
                        .ge(Promotion::getEndTime, now)
        );
    }

    /**
     * 匹配店铺当前生效的促销活动（供下单流程调用）。
     */
    public List<Promotion> matchActive(Long shopId) {
        return listActiveByShop(shopId);
    }

    /**
     * 满赠信息（type=3 促销命中后的赠品配置）。
     *
     * @param giftProductId 赠品商品 ID
     * @param giftSkuId     赠品 SKU ID（须属于 giftProductId）
     * @param giftQuantity  赠送数量
     */
    public record GiftInfo(Long giftProductId, Long giftSkuId, Integer giftQuantity) {
    }

    /**
     * M-01 修复：匹配店铺当前生效的满赠促销（type=3）。
     * <p>ruleJson = {"threshold":150.00,"giftProductId":5001,"giftSkuId":50011,"giftQuantity":1}，
     * 商品金额（不含运费）达到 threshold 时返回赠品配置；不达标/配置非法/解析失败返回 null（容错）。
     * 满赠不产生金额抵扣（金额计算维持 0），赠品行由下单处理器插入。</p>
     *
     * @param shopId      下单店铺 ID
     * @param goodsAmount 该分组商品金额（不含运费）
     * @return 命中满赠的赠品配置，未命中返回 null
     */
    public GiftInfo matchGift(Long shopId, BigDecimal goodsAmount) {
        if (goodsAmount == null || shopId == null) {
            return null;
        }
        List<Promotion> promotions = listActiveByShop(shopId);
        for (Promotion p : promotions) {
            if (p.getType() == null || p.getType() != 3 || p.getRuleJson() == null || p.getRuleJson().isEmpty()) {
                continue;
            }
            try {
                java.util.Map<String, Object> rule = OBJECT_MAPPER.readValue(p.getRuleJson(), java.util.Map.class);
                Object thresholdObj = rule.getOrDefault("threshold", 0);
                BigDecimal threshold = new BigDecimal(thresholdObj.toString());
                if (goodsAmount.compareTo(threshold) < 0) {
                    continue;
                }
                Object giftProductObj = rule.get("giftProductId");
                Object giftSkuObj = rule.get("giftSkuId");
                if (giftProductObj == null || giftSkuObj == null) {
                    log.warn("[促销] 满赠配置缺少 giftProductId/giftSkuId promotionId={}", p.getId());
                    continue;
                }
                int giftQuantity = ((Number) rule.getOrDefault("giftQuantity", 1)).intValue();
                if (giftQuantity <= 0) {
                    giftQuantity = 1;
                }
                // 安全修复：赠送数量设置合理上限，防止恶意/错误配置的巨额赠品拖垮库存与订单
                if (giftQuantity > 99) {
                    log.warn("[促销] 满赠赠送数量超过上限99，跳过该促销 promotionId={} giftQuantity={}", p.getId(), giftQuantity);
                    continue;
                }
                log.info("[促销] 满赠命中 shopId={} 金额={} 赠送 SKU={} ×{}", shopId, goodsAmount, giftSkuObj, giftQuantity);
                return new GiftInfo(Long.valueOf(giftProductObj.toString()), Long.valueOf(giftSkuObj.toString()), giftQuantity);
            } catch (com.fasterxml.jackson.core.JsonProcessingException | ClassCastException | NumberFormatException e) {
                log.warn("[促销] 解析满赠 rule_json 失败 promotionId={} rule={}", p.getId(), p.getRuleJson(), e);
            }
        }
        return null;
    }

    /**
     * 查询所有进行中促销（消费者端）。
     */
    public List<Promotion> listActive() {
        LocalDateTime now = LocalDateTime.now();
        return promotionMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Promotion>()
                        .eq(Promotion::getStatus, 1)
                        .eq(Promotion::getIsDeleted, 0)
                        .le(Promotion::getStartTime, now)
                        .ge(Promotion::getEndTime, now)
        );
    }

    /**
     * 查询所有促销（管理端，含已下线/删除）。
     */
    public List<Promotion> listAll() {
        return promotionMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Promotion>()
                        .orderByDesc(Promotion::getCreateTime)
        );
    }

    /**
     * 创建促销活动（管理端）。
     * <p>M-06 修复：入参校验（名称/类型/scope/时间窗/rule_json 合法性）。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void create(Promotion promotion) {
        validatePromotion(promotion);
        // 第10批 P1：显式初始化状态与软删标记，避免依赖数据库默认值/请求体透传
        if (promotion.getStatus() == null) {
            promotion.setStatus(1);
        }
        promotion.setIsDeleted(0);
        promotionMapper.insert(promotion);
        log.info("[促销] 管理员创建促销 name={} type={} scope={}", promotion.getName(), promotion.getType(), promotion.getScope());
    }

    /**
     * 更新促销活动（管理端）。
     * <p>M-06 修复：同 create 校验（部分更新场景仅校验非 null 字段）。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void update(Promotion promotion) {
        validatePromotion(promotion);
        if (promotion.getId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "促销ID不能为空");
        }
        // 第9批 P1：更新前校验记录存在且未软删，禁止更新不存在/已删除活动
        Promotion existing = promotionMapper.selectById(promotion.getId());
        if (existing == null || Integer.valueOf(1).equals(existing.getIsDeleted())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "促销活动不存在");
        }
        promotionMapper.updateById(promotion);
        log.info("[促销] 管理员更新促销 id={}", promotion.getId());
    }

    /**
     * M-06 修复：管理端促销入参校验。
     */
    private void validatePromotion(Promotion p) {
        if (p == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "促销信息不能为空");
        }
        if (p.getName() == null || p.getName().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "促销名称不能为空");
        }
        if (p.getName().length() > 50) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "促销名称过长（≤50）");
        }
        if (p.getType() == null || (p.getType() < 1 || p.getType() > 3)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "促销类型仅支持 1=限时折扣/2=满减/3=满赠（组合套餐 type=4 暂未开放）");
        }
        if (p.getScope() == null || p.getScope().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "促销范围 scope 不能为空");
        }
        // A-2 收紧：计算逻辑（listActiveByShop）仅支持 SHOP 匹配，放开 PRODUCT/CATEGORY 会造成"建了不生效"
        if (!"SHOP".equals(p.getScope())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "当前版本促销范围仅支持 SHOP（店铺级）；PRODUCT/CATEGORY 级为后续扩展");
        }
        if (p.getScopeId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "促销范围 scopeId（店铺ID）不能为空");
        }
        // #25 L-1：校验店铺存在且营业中（单测未注入 mapper 时跳过）
        if (shopMapper != null) {
            var shop = shopMapper.selectById(p.getScopeId());
            if (shop == null || Integer.valueOf(1).equals(shop.getIsDeleted())
                    || !Integer.valueOf(1).equals(shop.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "促销适用店铺不存在或已停业");
            }
        }
        if (p.getStartTime() == null || p.getEndTime() == null) {
            // 审计修复（P1-12）：时间窗必填——缺省时间会导致促销"建了不生效"或永久生效
            throw new BusinessException(ErrorCode.PARAM_ERROR, "活动开始/结束时间不能为空");
        }
        if (!p.getEndTime().isAfter(p.getStartTime())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "活动结束时间必须晚于开始时间");
        }
        if (p.getRuleJson() == null || p.getRuleJson().isBlank()) {
            // 审计修复（P1-12）：rule_json 必填，空规则促销不会产生任何优惠
            throw new BusinessException(ErrorCode.PARAM_ERROR, "活动规则 rule_json 不能为空");
        }
        try {
            java.util.Map<String, Object> rule = OBJECT_MAPPER.readValue(p.getRuleJson(), java.util.Map.class);
            validateRuleFields(p, rule);
            OBJECT_MAPPER.readTree(p.getRuleJson());
        } catch (BusinessException e) {
            throw e;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "活动规则 rule_json 必须是合法 JSON");
        }
    }

    /** 第8批 P2：按促销类型校验 rule_json 必需字段与类型。 */
    @SuppressWarnings("unchecked")
    private void validateRuleFields(Promotion p, java.util.Map<String, Object> rule) {
        if (rule == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "活动规则 rule_json 不能为空");
        }
        switch (p.getType()) {
            case 1 -> {
                Object v = rule.get("discountPercent");
                if (v == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "限时折扣规则缺少 discountPercent");
                }
                try {
                    double percent = v instanceof Number n ? n.doubleValue()
                            : Double.parseDouble(String.valueOf(v).trim());
                    if (percent <= 0.0 || percent >= 1.0) {
                        throw new BusinessException(ErrorCode.PARAM_ERROR, "折扣比例 discountPercent 必须在 (0,1) 之间");
                    }
                } catch (BusinessException e) {
                    throw e;
                } catch (NumberFormatException e) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "折扣比例 discountPercent 必须为数字");
                }
            }
            case 2 -> {
                if (rule.get("threshold") == null || rule.get("reduce") == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "满减规则缺少 threshold 或 reduce");
                }
                // 第9批 P1：严格解析数字，禁止非数字字符串经 toDecimal 静默变 0 通过校验
                BigDecimal threshold = requirePositiveDecimal(rule.get("threshold"), "满减门槛 threshold");
                BigDecimal reduce = requirePositiveDecimal(rule.get("reduce"), "满减金额 reduce");
                if (reduce.compareTo(threshold) >= 0) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "满减金额 reduce 必须小于门槛 threshold");
                }
            }
            case 3 -> {
                if (rule.get("threshold") == null || rule.get("giftProductId") == null || rule.get("giftSkuId") == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "满赠规则缺少 threshold/giftProductId/giftSkuId");
                }
                requirePositiveDecimal(rule.get("threshold"), "满赠门槛 threshold");
                requirePositiveLong(rule.get("giftProductId"), "赠品商品ID giftProductId");
                requirePositiveLong(rule.get("giftSkuId"), "赠品SKU ID giftSkuId");
                if (rule.get("giftQuantity") != null) {
                    long quantity = requirePositiveLong(rule.get("giftQuantity"), "赠送数量 giftQuantity");
                    if (quantity > 99) {
                        throw new BusinessException(ErrorCode.PARAM_ERROR, "赠送数量 giftQuantity 不能超过99");
                    }
                }
            }
            case 4 -> {
                if (rule.get("packagePrice") == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "组合套餐规则缺少 packagePrice");
                }
                requirePositiveDecimal(rule.get("packagePrice"), "套餐价 packagePrice");
            }
            default -> {
                // type 已在前面校验
            }
        }
    }

    /** 第9批 P1：规则数字字段严格解析（拒绝非数字并校验正数）。 */
    private static BigDecimal requirePositiveDecimal(Object value, String label) {
        try {
            BigDecimal decimal = value instanceof BigDecimal bd ? bd : new BigDecimal(String.valueOf(value).trim());
            if (decimal.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, label + "必须大于 0");
            }
            return decimal;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "必须为数字");
        }
    }

    /** 第9批 P1：规则 ID / 数量字段严格解析为正整数。 */
    private static long requirePositiveLong(Object value, String label) {
        try {
            BigDecimal decimal = new BigDecimal(String.valueOf(value).trim());
            long parsed = decimal.longValueExact();
            if (parsed <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, label + "必须为正整数");
            }
            return parsed;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "必须为正整数");
        }
    }

    /**
     * 提前下线促销活动（status 置为 0）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void offline(Long promotionId) {
        Promotion promotion = new Promotion();
        promotion.setId(promotionId);
        promotion.setStatus(0);
        promotionMapper.updateById(promotion);
        log.info("[促销] 管理员下线促销 id={}", promotionId);
    }

    /**
     * 删除促销活动（软删除）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long promotionId) {
        // 审计修复（第6批 P0-1）：isDeleted 为 MP @TableLogic 字段，改走 deleteById 真正逻辑删除
        promotionMapper.deleteById(promotionId);
        log.info("[促销] 管理员删除促销 id={}", promotionId);
    }

    /**
     * 根据 ID 查询促销活动。
     */
    public Promotion getById(Long promotionId) {
        return promotionMapper.selectById(promotionId);
    }
}
