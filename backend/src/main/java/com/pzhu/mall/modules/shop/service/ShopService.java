package com.pzhu.mall.modules.shop.service;

import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.shop.entity.Shop;
import com.pzhu.mall.modules.shop.mapper.ShopMapper;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import com.pzhu.mall.modules.shop.dto.ShopApplyDTO;
import com.pzhu.mall.modules.shop.dto.ShopUpdateDTO;
import com.pzhu.mall.modules.shop.vo.ShopApplyStatusVO;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
public class ShopService {

    private final ShopMapper shopMapper;
    private final UserMapper userMapper;

    /** 角色升级后清除账号状态缓存，使新角色立即生效（JwtInterceptor 以缓存/DB 中的角色为准） */
    @javax.annotation.Resource
    private com.pzhu.mall.security.AccountStatusService accountStatusService;

    public ShopService(ShopMapper shopMapper, UserMapper userMapper) {
        this.shopMapper = shopMapper;
        this.userMapper = userMapper;
    }

    /**
     * 商家入驻申请。
     */
    @Transactional(rollbackFor = Exception.class)
    public ShopApplyStatusVO apply(Long merchantUserId, ShopApplyDTO dto) {
        // SH-02 修复：空请求体防护（controller @Validated 仅校验非 null 请求体）
        if (dto == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入驻申请信息不能为空");
        }
        // 第7批 P2-12：营业执照图片 URL 统一安全校验（禁止 javascript:/协议相对 // 等）
        com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(dto.getLicenseImage(), "营业执照图片");
        // 查询是否已有申请记录
        var qw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Shop>();
        qw.eq(Shop::getMerchantUserId, merchantUserId).eq(Shop::getIsDeleted, 0);
        Shop exist = shopMapper.selectOne(qw);

        if (exist != null) {
            // 已有且状态为 待审核/正常/已禁用，不允许重复申请
            if (exist.getStatus() == 0 || exist.getStatus() == 1 || exist.getStatus() == 3) {
                throw new BusinessException(ErrorCode.PARAM_ERROR);
            }
            // status == 2（已拒绝），允许重新提交，复用同一条记录
            // #30：列级更新，避免整行 updateById 覆盖并发写入的 status/level 等字段
            shopMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Shop>()
                    .set(Shop::getName, dto.getName())
                    .set(Shop::getContactName, dto.getContactName())
                    .set(Shop::getContactPhone, dto.getContactPhone())
                    .set(Shop::getLicenseNo, dto.getLicenseNo())
                    .set(Shop::getLicenseImage, dto.getLicenseImage())
                    .set(Shop::getApplyReason, dto.getApplyReason())
                    .set(Shop::getStatus, 0)
                    .set(Shop::getRejectReason, null)
                    .set(Shop::getUpdateTime, LocalDateTime.now())
                    .eq(Shop::getId, exist.getId())
                    .eq(Shop::getIsDeleted, 0));
            exist.setStatus(0);
            exist.setRejectReason(null);
            return toStatusVO(exist);
        }

        // 无记录，新增
        Shop shop = new Shop();
        shop.setMerchantUserId(merchantUserId);
        shop.setName(dto.getName());
        shop.setContactName(dto.getContactName());
        shop.setContactPhone(dto.getContactPhone());
        shop.setLicenseNo(dto.getLicenseNo());
        shop.setLicenseImage(dto.getLicenseImage());
        shop.setApplyReason(dto.getApplyReason());
        shop.setStatus(0);
        shop.setLevel(1);
        shop.setIsDeleted(0);
        try {
            shopMapper.insert(shop);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // 审计修复（P1-13）：uk_merchant_user_id 唯一键冲突（并发重复提交入驻申请）
            // 原实现直接抛 DuplicateKeyException → 500；转为可读业务错误
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请勿重复提交入驻申请");
        }
        return toStatusVO(shop);
    }

    /**
     * 查询入驻申请状态。
     */
    public ShopApplyStatusVO applyStatus(Long merchantUserId) {
        var qw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Shop>();
        qw.eq(Shop::getMerchantUserId, merchantUserId).eq(Shop::getIsDeleted, 0);
        Shop shop = shopMapper.selectOne(qw);
        if (shop == null) {
            return new ShopApplyStatusVO();
        }
        return toStatusVO(shop);
    }

    /**
     * 获取当前商家的店铺信息。
     */
    public Shop getMerchantShop(Long merchantUserId) {
        return getMerchantShopByStatus(merchantUserId, false);
    }

    /**
     * #20：履约类操作（订单查看/发货、退款审核、统计）允许冻结店铺(status=3)继续处理存量订单。
     */
    public Shop getMerchantShopForFulfillment(Long merchantUserId) {
        return getMerchantShopByStatus(merchantUserId, true);
    }

    private Shop getMerchantShopByStatus(Long merchantUserId, boolean allowFrozen) {
        var qw = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Shop>();
        qw.eq(Shop::getMerchantUserId, merchantUserId)
                .eq(Shop::getIsDeleted, 0);
        if (allowFrozen) {
            qw.in(Shop::getStatus, 1, 3);
        } else {
            qw.eq(Shop::getStatus, 1);
        }
        Shop shop = shopMapper.selectOne(qw);
        if (shop == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return shop;
    }

    /**
     * 更新店铺信息（仅允许更新 name/logo/description/decorationConfig）。
     *
     * <p>M-18 修复：逐字段 null 守卫，仅更新前端实际提交的字段，
     * 避免部分更新时 null 值污染实体（配合 updateById 的 NOT_NULL 策略形成双重保护）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateInfo(Long merchantUserId, ShopUpdateDTO dto) {
        Shop shop = getMerchantShop(merchantUserId); // 校验 status=1
        if (dto == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "更新内容不能为空");
        }
        // #19：只更新资料列并带 status=1 条件，禁止整行写回覆盖并发变更/撤销冻结
        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Shop> uw =
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Shop>()
                        .set(Shop::getUpdateTime, LocalDateTime.now())
                        .eq(Shop::getId, shop.getId())
                        .eq(Shop::getStatus, 1)
                        .eq(Shop::getIsDeleted, 0);
        if (dto.getName() != null) {
            if (dto.getName().trim().isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "店铺名称不能为空");
            }
            uw.set(Shop::getName, dto.getName().trim());
        }
        if (dto.getLogo() != null) {
            // 审计修复（P2）：Logo 只允许空值（清空）或站内相对路径 / http(s) 绝对地址，杜绝 javascript: 等注入
            com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(dto.getLogo(), "店铺 Logo");
            uw.set(Shop::getLogo, dto.getLogo().trim());
        }
        if (dto.getDescription() != null) {
            uw.set(Shop::getDescription, dto.getDescription());
        }
        if (dto.getDecorationConfig() != null) {
            // B-5：装修 JSON 校验（合法 JSON + 关键字段类型/长度）
            validateDecorationConfig(dto.getDecorationConfig());
            uw.set(Shop::getDecorationConfig, dto.getDecorationConfig());
        }
        int updated = shopMapper.update(null, uw);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "店铺状态已变更，无法更新资料");
        }
    }

    /**
     * B-5 店铺装修增强：校验 decoration_config JSON（合法 JSON + 字段约束）。
     * <p>结构：{bannerImage, themeColor(#RRGGBB), announcement(≤200), intro(≤500)}</p>
     */
    private void validateDecorationConfig(String json) {
        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            if (!node.isObject()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "装修配置必须是 JSON 对象");
            }
            if (node.hasNonNull("bannerImage") && node.get("bannerImage").asText().length() > 500) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "Banner 图片URL最长500字符");
            }
            if (node.hasNonNull("bannerImage")) {
                // 审计修复（P2）：bannerImage 仅允许空值或 http(s):// 或 / 开头
                com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(node.get("bannerImage").asText(), "Banner 图片");
            }
            if (node.hasNonNull("themeColor")) {
                String color = node.get("themeColor").asText();
                if (!color.matches("^#[0-9a-fA-F]{6}$")) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "主题色格式须为 #RRGGBB");
                }
            }
            if (node.hasNonNull("announcement") && node.get("announcement").asText().length() > 200) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "店铺公告最长200字符");
            }
            if (node.hasNonNull("intro") && node.get("intro").asText().length() > 500) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "店铺简介最长500字符");
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "装修配置必须是合法 JSON");
        }
    }

    /**
     * 管理员审核店铺。
     *
     * <p>AD-01 修复：审核通过（approved=true）时，在同一事务内将店铺所属用户的角色
     * 升级为 2（商家），使商家端 /api/merchant/* 与前端 /merchant 路由立即可用，
     * 消除"入驻成功但商家端 403"的业务断裂。
     */
    @Transactional(rollbackFor = Exception.class)
    public void audit(Long shopId, boolean approved, String reason) {
        Shop shop = shopMapper.selectById(shopId);
        if (shop == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // H-09 + M-17 修复：仅允许审核"待审核"(status=0) 状态的店铺，
        // 使用 WHERE status=0 的原子更新，防止两个管理员并发审核时后写覆盖前写
        int updated = shopMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Shop>()
                        .set(Shop::getStatus, approved ? 1 : 2)
                        .set(Shop::getRejectReason, approved ? null : reason)
                        .set(Shop::getUpdateTime, LocalDateTime.now())
                        .eq(Shop::getId, shopId)
                        .eq(Shop::getStatus, 0)
        );
        if (updated == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "店铺不处于待审核状态，无法审核");
        }
        // AD-01 修复：审核通过 → 联动升级商家角色（role=2），与店铺状态更新同事务
        if (approved && shop.getMerchantUserId() != null) {
            // 审计修复（P2）：仅把普通用户(role=1)升级为商家，避免管理员(role=3)被误降级为商家
            userMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                            .set(User::getRole, 2)
                            .eq(User::getId, shop.getMerchantUserId())
                            .eq(User::getRole, 1)
                            .eq(User::getIsDeleted, 0)
            );
            // 角色缓存立即失效，审核通过后旧 token 即可按商家角色访问（无需重新登录）
            // 审计修复（P1-4）：延迟到事务提交后执行，避免"缓存已清但事务回滚"或
            // "缓存已清但事务未提交、并发请求回填旧角色"的竞态
            if (accountStatusService != null) {
                Long merchantUserId = shop.getMerchantUserId();
                com.pzhu.mall.common.util.AfterCommitExecutor.run(
                        () -> accountStatusService.evict(merchantUserId),
                        "店铺审核通过后失效账号角色缓存 userId=" + merchantUserId);
            }
        }
    }

    /**
     * 获取商家店铺 ID（校验 status=1），供其他 Service 调用。
     */
    public Long getMerchantShopIdOrThrow(Long merchantUserId) {
        Shop shop = getMerchantShop(merchantUserId);
        return shop.getId();
    }

    /** #20：履约类操作获取店铺 ID（允许冻结店铺 status=3）。 */
    public Long getMerchantShopIdForFulfillmentOrThrow(Long merchantUserId) {
        Shop shop = getMerchantShopForFulfillment(merchantUserId);
        return shop.getId();
    }

    private ShopApplyStatusVO toStatusVO(Shop shop) {
        ShopApplyStatusVO vo = new ShopApplyStatusVO();
        vo.setHasApplied(true);
        vo.setShopId(shop.getId());
        vo.setStatus(shop.getStatus());
        vo.setRejectReason(shop.getRejectReason());
        return vo;
    }
}
