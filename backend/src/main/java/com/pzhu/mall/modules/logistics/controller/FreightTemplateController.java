package com.pzhu.mall.modules.logistics.controller;

import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.modules.logistics.entity.FreightTemplate;
import com.pzhu.mall.modules.logistics.service.FreightService;
import com.pzhu.mall.modules.logistics.service.LogisticsQueryService;
import com.pzhu.mall.modules.shop.service.ShopService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.List;

/**
 * 运费模板控制器（商家端 + 消费者计算 + 物流查询）。
 */
@Tag(name = "运费与物流")
@RestController
@RequestMapping("/api")
public class FreightTemplateController {

    @Resource
    private FreightService freightService;

    @Resource
    private ShopService shopService;

    @Resource
    private LogisticsQueryService logisticsQueryService;

    @Resource
    private com.pzhu.mall.modules.order.mapper.OrderMapper orderMapper;

    @Resource
    private com.pzhu.mall.common.idempotency.IdempotencyService idempotencyService;

    // ==================== 商家端 ====================

    @Operation(summary = "运费模板列表（商家）")
    @RequireRole(2)
    @GetMapping("/merchant/freight-templates")
    public Result<List<FreightTemplate>> merchantList() {
        Long shopId = getShopId();
        return Result.success(freightService.listByShop(shopId));
    }

    @Operation(summary = "保存运费模板（商家）")
    @RequireRole(2)
    @PostMapping("/merchant/freight-templates")
    public Result<Void> merchantSave(@org.springframework.validation.annotation.Validated @RequestBody FreightTemplateDTO dto) {
        // #25 L-9：默认运费/包邮门槛/区域规则统一两位小数与边界校验（创建与更新共用）
        requireMoneyScale(dto.getDefaultFee(), "默认运费");
        requireMoneyScale(dto.getFreeShippingThreshold(), "包邮门槛");
        if (dto.getDefaultFee() != null && dto.getDefaultFee().compareTo(java.math.BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "默认运费不能为负数");
        }
        if (dto.getFreeShippingThreshold() != null && dto.getFreeShippingThreshold().compareTo(java.math.BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "包邮门槛不能为负数");
        }
        FreightTemplate validated = new FreightTemplate();
        validated.setDefaultFee(dto.getDefaultFee());
        validated.setFreeShippingThreshold(dto.getFreeShippingThreshold());
        validated.setRegionRuleJson(dto.getRegionRuleJson());
        FreightService.validateTemplateFields(validated);
        dto.setRegionRuleJson(validated.getRegionRuleJson());
        Long uid = com.pzhu.mall.security.LoginUserContext.getCurrentUserId();
        Long shopId = getShopId();
        // #25 N-05：校验通过后再占用幂等键，保存失败释放
        if (idempotencyService != null) idempotencyService.check("freight-template", uid);
        // H-05 修复：使用 DTO 接收并强制绑定当前店铺，防止传入他人模板 ID 覆盖其运费模板（IDOR）
        boolean ok = false;
        try {
        FreightTemplate template = new FreightTemplate();
        template.setName(dto.getName());
        template.setRegionRuleJson(dto.getRegionRuleJson());
        template.setFreeShippingThreshold(dto.getFreeShippingThreshold());
        template.setDefaultFee(dto.getDefaultFee());
        template.setShopId(shopId);
        template.setIsDeleted(0);
        if (dto.getId() != null) {
            FreightTemplate existing = freightService.getById(dto.getId());
            if (existing == null || !shopId.equals(existing.getShopId())) {
                throw new BusinessException(ErrorCode.NOT_FOUND);
            }
            // #25 L-2：显式列级更新，freeShippingThreshold=null 必须写回 NULL（updateById 会忽略 null 导致清不掉旧门槛）
            var uw = new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FreightTemplate>()
                    .set(FreightTemplate::getName, dto.getName())
                    .set(FreightTemplate::getRegionRuleJson, dto.getRegionRuleJson())
                    .set(FreightTemplate::getDefaultFee, dto.getDefaultFee())
                    .eq(FreightTemplate::getId, dto.getId())
                    .eq(FreightTemplate::getShopId, shopId)
                    .eq(FreightTemplate::getIsDeleted, 0);
            if (dto.getFreeShippingThreshold() == null) {
                uw.setSql("free_shipping_threshold = NULL");
            } else {
                uw.set(FreightTemplate::getFreeShippingThreshold, dto.getFreeShippingThreshold());
            }
            freightService.updateTemplate(uw);
            ok = true;
            return Result.success();
        }
        freightService.save(template);
            ok = true;
            return Result.success();
        } finally {
            if (!ok && idempotencyService != null) idempotencyService.release("freight-template", uid);
        }
    }

    @Operation(summary = "计算运费")
    // 审计修复（P1-12）：补 @RequireRole(2)。该端点挂在 /api/merchant/** 下，
    // 原实现无角色校验，消费者/未登录也能调用商家端运费试算接口。
    @RequireRole(2)
    @GetMapping("/merchant/freight-templates/calculate")
    public Result<BigDecimal> calculate(@RequestParam(required = false) Long shopId,
                                        @RequestParam String province,
                                        @RequestParam BigDecimal goodsAmount) {
        // 第6批 P1-7：修复水平越权（IDOR）——强制绑定当前商家所属店铺，
        // 入参 shopId 仅在显式传入且与当前店铺不一致时拒绝，最终一律以 getShopId() 为准
        Long currentShopId = getShopId();
        if (shopId != null && !shopId.equals(currentShopId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权计算其他店铺运费");
        }
        return Result.success(freightService.calculate(currentShopId, province, goodsAmount));
    }

    // ==================== 物流查询 ====================

    @Operation(summary = "查询物流轨迹")
    @GetMapping("/logistics/{orderId}/track")
    public Result<String> track(@PathVariable Long orderId) {
        // L2-04 修复：校验订单归属——消费者只能查自己的订单，商家只能查本店铺订单
        Long currentUserId = LoginUserContext.getCurrentUserId();
        if (currentUserId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        com.pzhu.mall.modules.order.entity.Order order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        Integer role = LoginUserContext.getCurrentRole();
        boolean isConsumer = role == null || role == 1;
        if (isConsumer) {
            if (order.getUserId() == null || !order.getUserId().equals(currentUserId)) {
                throw new BusinessException(ErrorCode.NOT_FOUND);
            }
        } else if (role == 3) {
            // 管理员可查看任意订单物流
        } else {
            // 商家：必须能解析出所属店铺且订单归属本店铺；此前 shopId==null 会跳过校验导致越权
            Long shopId = getShopIdQuietly(currentUserId);
            if (shopId == null || order.getShopId() == null || !order.getShopId().equals(shopId)) {
                throw new BusinessException(ErrorCode.NOT_FOUND);
            }
        }
        try {
            String result = logisticsQueryService.query(orderId);
            return Result.success(result);
        } catch (Exception e) {
            // 第三方查询失败时降级返回提示，不抛出异常中断请求
            return Result.success("{\"status\":\"物流信息暂不可用\",\"tracks\":[]}");
        }
    }

    // ==================== 工具方法 ====================

    private static void requireMoneyScale(java.math.BigDecimal value, String label) {
        if (value != null && value.stripTrailingZeros().scale() > 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "最多保留两位小数");
        }
    }

    private Long getShopId() {
        Long userId = LoginUserContext.getCurrentUserId();
        return shopService.getMerchantShopIdOrThrow(userId);
    }

    /** 静默获取店铺 ID（非商家返回 null，用于商家/管理员物流归属校验） */
    private Long getShopIdQuietly(Long userId) {
        try {
            return shopService.getMerchantShopIdOrThrow(userId);
        } catch (Exception e) {
            return null;
        }
    }

    /** 运费模板编辑 DTO（仅包含允许客户端控制的字段）。 */
    public static class FreightTemplateDTO {
        private Long id;
        // 审计修复（P1-12）：freight_template.name 为 VARCHAR(50) NOT NULL，
        // 原实现无任何校验，空名/超长名会直接触发 DB 报错 500
        @javax.validation.constraints.NotBlank(message = "模板名称不能为空")
        @javax.validation.constraints.Size(max = 50, message = "模板名称最长50字符")
        private String name;
        private String regionRuleJson;
        private java.math.BigDecimal freeShippingThreshold;
        private java.math.BigDecimal defaultFee;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getRegionRuleJson() { return regionRuleJson; }
        public void setRegionRuleJson(String regionRuleJson) { this.regionRuleJson = regionRuleJson; }
        public java.math.BigDecimal getFreeShippingThreshold() { return freeShippingThreshold; }
        public void setFreeShippingThreshold(java.math.BigDecimal freeShippingThreshold) { this.freeShippingThreshold = freeShippingThreshold; }
        public java.math.BigDecimal getDefaultFee() { return defaultFee; }
        public void setDefaultFee(java.math.BigDecimal defaultFee) { this.defaultFee = defaultFee; }
    }
}
