package com.pzhu.mall.modules.admin.controller;

import com.pzhu.mall.common.result.Result;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.shop.entity.Shop;
import com.pzhu.mall.modules.shop.mapper.ShopMapper;
import com.pzhu.mall.modules.shop.service.ShopService;
import com.pzhu.mall.modules.shop.vo.ShopVO;
import com.pzhu.mall.modules.admin.service.OperationLogService;
import com.pzhu.mall.security.LoginUserContext;
import com.pzhu.mall.security.RequireRole;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.util.List;

/**
 * 管理员端店铺审核控制器。
 */
@Tag(name = "管理员-店铺管理")
@RestController
@RequestMapping("/api/admin/shops")
@RequireRole(3)
public class AdminShopController {

    private static final Logger log = LoggerFactory.getLogger(AdminShopController.class);

    @Resource
    private ShopService shopService;

    @Resource
    private ShopMapper shopMapper;

    @Resource
    private OperationLogService operationLogService;

    @Resource
    private com.pzhu.mall.modules.product.mapper.ProductMapper productMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Operation(summary = "店铺列表")
    @GetMapping
    public Result<PageResult<ShopVO>> list(@RequestParam(defaultValue = "1") Integer pageNum,
                                           @RequestParam(defaultValue = "10") Integer pageSize,
                                           @RequestParam(required = false) Integer status) {
        var qw = new LambdaQueryWrapper<Shop>().eq(Shop::getIsDeleted, 0);
        if (status != null) {
            qw.eq(Shop::getStatus, status);
        }
        qw.orderByDesc(Shop::getCreateTime);

        // 审计修复（P2）：分页参数空值/下界保护（pageNum>=1，pageSize∈[1,100]）
        int safePageNum = com.pzhu.mall.common.util.SqlLikeUtils.safePageNum(pageNum);
        int safePageSize = com.pzhu.mall.common.util.SqlLikeUtils.safePageSize(pageSize, 10);
        Page<Shop> page = new Page<>(safePageNum, safePageSize);
        var mpPage = shopMapper.selectPage(page, qw);

        List<ShopVO> voList = mpPage.getRecords().stream()
                .map(s -> {
                    ShopVO vo = new ShopVO();
                    vo.setId(s.getId());
                    vo.setMerchantUserId(s.getMerchantUserId());
                    vo.setName(s.getName());
                    // 审计修复（P1-8）：补齐等级回填，原实现漏掉导致管理端商家列表恒显示 0 星
                    vo.setLevel(s.getLevel());
                    vo.setStatus(s.getStatus());
                    vo.setContactName(s.getContactName());
                    vo.setContactPhone(s.getContactPhone());
                    vo.setApplyReason(s.getApplyReason());
                    vo.setRejectReason(s.getRejectReason());
                    vo.setCreateTime(s.getCreateTime());
                    vo.setUpdateTime(s.getUpdateTime());
                    return vo;
                })
                .toList();

        return Result.success(new PageResult<>(mpPage.getTotal(), safePageNum, safePageSize, mpPage.getPages(), voList));
    }

    @Operation(summary = "审核店铺")
    @PutMapping("/{id}/audit")
    public Result<Void> audit(@PathVariable Long id, @org.springframework.validation.annotation.Validated @RequestBody AuditDTO dto) {
        shopService.audit(id, dto.getApproved(), dto.getReason());
        Long operatorId = LoginUserContext.getCurrentUserId();
        operationLogService.record(
                operatorId,
                dto.getApproved() ? "审核店铺通过" : "审核店铺拒绝",
                "店铺#" + id
        );
        return Result.success();
    }

    @Operation(summary = "冻结/解冻店铺（1 正常 <-> 3 冻结）")
    @PutMapping("/{id}/status")
    @org.springframework.transaction.annotation.Transactional(rollbackFor = Exception.class)
    public Result<Void> updateStatus(@PathVariable Long id,
                                     @org.springframework.validation.annotation.Validated @RequestBody StatusDTO dto) {
        Integer target = dto.getStatus();
        if (target == null || (target != 1 && target != 3)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "店铺状态仅支持 1=正常 / 3=冻结");
        }
        Shop shop = shopMapper.selectById(id);
        if (shop == null || Integer.valueOf(1).equals(shop.getIsDeleted())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "店铺不存在");
        }
        int expected = target == 3 ? 1 : 3;
        // 原子条件更新：仅允许 1 <-> 3 合法流转，防并发重复冻结/解冻
        int rows = shopMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Shop>()
                .set(Shop::getStatus, target)
                .eq(Shop::getId, id)
                .eq(Shop::getIsDeleted, 0)
                .eq(Shop::getStatus, expected));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    target == 3 ? "仅正常营业店铺可冻结" : "仅冻结店铺可解冻");
        }
        // 第11批 P1：冻结店铺时同步下架该店全部在售商品，冻结期间消费者无法浏览/下单
        if (target == 3) {
            List<com.pzhu.mall.modules.product.entity.Product> onlineProducts = productMapper.selectList(
                    new LambdaQueryWrapper<com.pzhu.mall.modules.product.entity.Product>()
                            .select(com.pzhu.mall.modules.product.entity.Product::getId)
                            .eq(com.pzhu.mall.modules.product.entity.Product::getShopId, id)
                            .eq(com.pzhu.mall.modules.product.entity.Product::getStatus, 1)
                            .eq(com.pzhu.mall.modules.product.entity.Product::getIsDeleted, 0));
            productMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<
                            com.pzhu.mall.modules.product.entity.Product>()
                            .set(com.pzhu.mall.modules.product.entity.Product::getStatus, 0)
                            .eq(com.pzhu.mall.modules.product.entity.Product::getShopId, id)
                            .eq(com.pzhu.mall.modules.product.entity.Product::getStatus, 1)
                            .eq(com.pzhu.mall.modules.product.entity.Product::getIsDeleted, 0));
            // 事务提交后清理这些商品的相似推荐缓存（与单商品下架口径一致，24h TTL 兜底）
            if (onlineProducts != null && !onlineProducts.isEmpty()) {
                List<Long> productIds = onlineProducts.stream()
                        .map(com.pzhu.mall.modules.product.entity.Product::getId)
                        .toList();
                com.pzhu.mall.common.util.AfterCommitExecutor.run(
                        () -> evictSimilarCache(productIds),
                        "冻结店铺后清理相似推荐缓存 shopId=" + id);
            }
        }
        Long operatorId = LoginUserContext.getCurrentUserId();
        operationLogService.record(operatorId, target == 3 ? "冻结店铺" : "解冻店铺", "店铺#" + id);
        return Result.success();
    }

    private void evictSimilarCache(List<Long> productIds) {
        if (stringRedisTemplate == null || productIds == null || productIds.isEmpty()) {
            return;
        }
        try {
            String prefix = com.pzhu.mall.common.config.RedisKeyPrefix.RECOMMEND + ":similar:";
            for (Long productId : productIds) {
                if (productId == null) {
                    continue;
                }
                stringRedisTemplate.delete(prefix + productId);
                stringRedisTemplate.delete(prefix + "empty:" + productId);
            }
        } catch (Exception e) {
            log.warn("[店铺] 清理相似推荐缓存失败 shop productIds={}（24h TTL 兜底）", productIds, e);
        }
    }

    public static class StatusDTO {
        @javax.validation.constraints.NotNull(message = "status 不能为空")
        private Integer status;
        public Integer getStatus() { return status; }
        public void setStatus(Integer status) { this.status = status; }
    }

    @Operation(summary = "调整商家等级")
    @PutMapping("/{id}/level")
    public Result<Void> updateLevel(@PathVariable Long id,
                                    @org.springframework.validation.annotation.Validated @RequestBody LevelDTO dto) {
        Shop shop = shopMapper.selectById(id);
        if (shop == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        shop.setLevel(dto.getLevel());
        shopMapper.updateById(shop);

        Long operatorId = LoginUserContext.getCurrentUserId();
        operationLogService.record(
                operatorId,
                "调整商家等级为" + dto.getLevel(),
                "店铺#" + id
        );
        return Result.success();
    }

    public static class AuditDTO {
        @javax.validation.constraints.NotNull(message = "approved 不能为空")
        private Boolean approved;
        @javax.validation.constraints.Size(max = 255, message = "审核原因最长255字符")
        private String reason;
        public Boolean getApproved() { return approved; }
        public void setApproved(Boolean approved) { this.approved = approved; }
        public String getReason() { return reason; }
        public void setReason(String reason) { this.reason = reason; }
    }

    public static class LevelDTO {
        @javax.validation.constraints.NotNull(message = "level 不能为空")
        @javax.validation.constraints.Min(value = 1, message = "等级最小为1")
        @javax.validation.constraints.Max(value = 5, message = "等级最大为5")
        private Integer level;
        public Integer getLevel() { return level; }
        public void setLevel(Integer level) { this.level = level; }
    }
}
