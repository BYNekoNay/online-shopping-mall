package com.pzhu.mall.modules.marketing.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.result.PageResult;
import com.pzhu.mall.modules.marketing.entity.Coupon;
import com.pzhu.mall.modules.marketing.entity.PointsExchangeLog;
import com.pzhu.mall.modules.marketing.entity.PointsGoods;
import com.pzhu.mall.modules.marketing.entity.PointsRecord;
import com.pzhu.mall.modules.marketing.entity.UserCoupon;
import com.pzhu.mall.modules.marketing.mapper.CouponMapper;
import com.pzhu.mall.modules.marketing.mapper.PointsExchangeLogMapper;
import com.pzhu.mall.modules.marketing.mapper.PointsGoodsMapper;
import com.pzhu.mall.modules.marketing.mapper.PointsRecordMapper;
import com.pzhu.mall.modules.marketing.mapper.UserCouponMapper;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 积分商城服务（C-1 积分兑换商品）。
 *
 * <p>兑换流程：校验商品/库存（原子扣减）→ 校验并扣积分（原子，不足回滚库存）→
 * 写积分流水(type=5) + 兑换记录快照。整体同一事务，任一步异常自动回滚。</p>
 */
@Service
public class PointsExchangeService {

    private static final Logger log = LoggerFactory.getLogger(PointsExchangeService.class);

    @Resource
    private PointsGoodsMapper pointsGoodsMapper;

    @Resource
    private PointsExchangeLogMapper pointsExchangeLogMapper;

    @Resource
    private PointsRecordMapper pointsRecordMapper;

    @Resource
    private UserMapper userMapper;

    @Resource
    private CouponMapper couponMapper;

    @Resource
    private UserCouponMapper userCouponMapper;

    // ==================== 消费者 ====================

    /** 兑换商品分页列表（仅上架）。 */
    public PageResult<PointsGoods> listGoods(int pageNum, int pageSize) {
        // 审计修复（P2）：分页参数空值/下界保护，pageSize 钳制到 [1,100]
        int safePageNum = Math.max(pageNum, 1);
        int safePageSize = Math.min(Math.max(pageSize, 1), 100);
        Page<PointsGoods> page = new Page<>(safePageNum, safePageSize);
        pointsGoodsMapper.selectPage(page,
                new LambdaQueryWrapper<PointsGoods>()
                        .eq(PointsGoods::getStatus, 1)
                        .eq(PointsGoods::getIsDeleted, 0)
                        .orderByDesc(PointsGoods::getCreateTime));
        return new PageResult<>(page.getTotal(), safePageNum, safePageSize,
                page.getPages(), page.getRecords());
    }

    /** 单次兑换数量上限：防止超大数量配合长整型/整型计算溢出（如 pointsCost * quantity 溢出为负数反而给用户加分） */
    private static final int MAX_EXCHANGE_QUANTITY = 99;

    /**
     * 兑换商品（原子扣库存 + 原子扣积分，不足回滚）。
     * <p>兼容旧调用方：无 requestId 时不做幂等去重（仅 DB 唯一键对带 requestId 的请求生效）。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void exchange(Long userId, Long goodsId, int quantity) {
        exchange(userId, goodsId, quantity, null);
    }

    /**
     * 兑换商品（原子扣库存 + 原子扣积分，不足回滚）。
     * <p>F-13 修复：客户端 requestId 幂等——同一用户同一 requestId 只允许成功兑换一次，
     * 由兑换记录表唯一键 {@code uk_user_request(user_id, request_id)} 兜底并发重复提交；
     * 重复请求抛业务异常并回滚本次库存/积分扣减。requestId 为空时不去重（兼容旧客户端）。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void exchange(Long userId, Long goodsId, int quantity, String requestId) {
        String normalizedRequestId = (requestId == null || requestId.isBlank()) ? null : requestId.trim();
        if (normalizedRequestId != null && normalizedRequestId.length() > 64) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "requestId 最长64字符");
        }
        if (normalizedRequestId != null) {
            // 快速路径：已存在同 (userId, requestId) 的兑换记录 → 重复提交直接拒绝
            // （并发下两请求同时通过此处时，由落库唯一键兜底，见下方 DuplicateKeyException 处理）
            Long existing = pointsExchangeLogMapper.selectCount(
                    new LambdaQueryWrapper<PointsExchangeLog>()
                            .eq(PointsExchangeLog::getUserId, userId)
                            .eq(PointsExchangeLog::getRequestId, normalizedRequestId));
            if (existing != null && existing > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "已提交过兑换申请，请勿重复操作");
            }
        }
        if (quantity <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "兑换数量必须大于0");
        }
        if (quantity > MAX_EXCHANGE_QUANTITY) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单次兑换数量不能超过" + MAX_EXCHANGE_QUANTITY);
        }
        PointsGoods goods = pointsGoodsMapper.selectById(goodsId);
        if (goods == null || !Integer.valueOf(1).equals(goods.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "兑换商品不存在或已下架");
        }
        if (goods.getPointsCost() == null || goods.getPointsCost() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "兑换商品积分配置异常");
        }
        // #24：优惠券类商品单次限兑 1 张（同一用户同一券模板仅持有一张，符合 user_coupon 唯一键）
        boolean couponGoods = Integer.valueOf(2).equals(goods.getGoodsType());
        if (couponGoods) {
            if (quantity != 1) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券类商品单次仅可兑换 1 张");
            }
            if (goods.getCouponId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券商品未绑定优惠券模板");
            }
        }
        // 安全修复：用 long 计算总积分并做上界校验，禁止 int 溢出为负（此前溢出后 points - 负数 = 加分）
        long costLong = (long) goods.getPointsCost() * quantity;
        if (costLong > Integer.MAX_VALUE) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "兑换所需积分超出范围");
        }
        int cost = (int) costLong;
        // 1. 原子扣库存（WHERE status=1 AND stock>=quantity 防并发超兑；参数化占位替代字符串拼接）
        int updated = pointsGoodsMapper.update(null,
                new LambdaUpdateWrapper<PointsGoods>()
                        .setSql("stock = stock - {0}", quantity)
                        .eq(PointsGoods::getId, goodsId)
                        .eq(PointsGoods::getStatus, 1)
                        .ge(PointsGoods::getStock, quantity));
        if (updated == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "兑换库存不足");
        }
        // 2. 原子扣积分（WHERE points>=cost）
        boolean pointsOk = userMapper.update(null,
                new LambdaUpdateWrapper<User>()
                        .setSql("points = points - {0}", cost)
                        .eq(User::getId, userId)
                        .ge(User::getPoints, cost)) > 0;
        if (!pointsOk) {
            // 第10批 P1：方法带 @Transactional，抛出运行时异常会整体回滚已扣减的库存，无需手动回滚
            throw new BusinessException(ErrorCode.PARAM_ERROR, "积分不足");
        }
        // 3. 写积分流水（type=5 商城兑换）+ 兑换记录快照
        PointsRecord record = new PointsRecord();
        record.setUserId(userId);
        record.setChangeAmount(-cost);
        record.setType(5);
        record.setCreateTime(LocalDateTime.now());
        pointsRecordMapper.insert(record);
        PointsExchangeLog logEntry = new PointsExchangeLog();
        logEntry.setUserId(userId);
        logEntry.setGoodsId(goodsId);
        logEntry.setPointsCost(cost);
        // L-07 修复：记录兑换数量，保证数量可追溯（不再只能靠总积分反推）
        logEntry.setQuantity(quantity);
        // F-13 修复：记录客户端幂等请求 ID（唯一键 uk_user_request 兜底并发重复提交）
        logEntry.setRequestId(normalizedRequestId);
        logEntry.setGoodsName(goods.getName());
        logEntry.setCreateTime(LocalDateTime.now());
        try {
            pointsExchangeLogMapper.insert(logEntry);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // 并发重复提交：另一事务已写入同 (userId, requestId) 记录；抛出以回滚本次库存/积分扣减
            throw new BusinessException(ErrorCode.PARAM_ERROR, "已提交过兑换申请，请勿重复操作");
        }
        // #24：优惠券类商品同事务发放 UserCoupon（任一步失败整体回滚库存/积分/流水）
        if (couponGoods) {
            issueCoupon(userId, goods.getCouponId());
        }
        log.info("[积分商城] 用户={} 兑换商品={} x{} 消耗{}积分", userId, goods.getName(), quantity, cost);
    }

    /** #24：兑换优惠券类商品时发放一张用户优惠券（原子扣模板库存 + 唯一键防重）。 */
    private void issueCoupon(Long userId, Long couponId) {
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null || Integer.valueOf(1).equals(coupon.getIsDeleted())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "绑定的优惠券不存在或已删除");
        }
        if (coupon.getValidTo() == null || LocalDateTime.now().isAfter(coupon.getValidTo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "绑定的优惠券已过期");
        }
        Long owned = userCouponMapper.selectCount(
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .eq(UserCoupon::getCouponId, couponId));
        if (owned != null && owned > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "您已持有该优惠券，请勿重复兑换");
        }
        int updated = couponMapper.update(null,
                new LambdaUpdateWrapper<Coupon>()
                        .setSql("received_count = received_count + 1")
                        .eq(Coupon::getId, couponId)
                        .eq(Coupon::getIsDeleted, 0)
                        .apply("received_count < stock"));
        if (updated == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券库存不足");
        }
        UserCoupon uc = new UserCoupon();
        uc.setUserId(userId);
        uc.setCouponId(couponId);
        uc.setStatus(0);
        uc.setCreateTime(LocalDateTime.now());
        try {
            userCouponMapper.insert(uc);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "您已持有该优惠券，请勿重复兑换");
        }
    }

    /** 我的兑换记录。 */
    public List<PointsExchangeLog> listMyLogs(Long userId, int limit) {
        return pointsExchangeLogMapper.selectList(
                new LambdaQueryWrapper<PointsExchangeLog>()
                        .eq(PointsExchangeLog::getUserId, userId)
                        .orderByDesc(PointsExchangeLog::getCreateTime)
                        .last("LIMIT " + Math.min(Math.max(limit, 1), 100)));
    }

    // ==================== 管理端 ====================

    public PageResult<PointsGoods> adminList(int pageNum, int pageSize) {
        int safePageNum = Math.max(pageNum, 1);
        int safePageSize = Math.min(Math.max(pageSize, 1), 100);
        Page<PointsGoods> page = new Page<>(safePageNum, safePageSize);
        pointsGoodsMapper.selectPage(page,
                new LambdaQueryWrapper<PointsGoods>()
                        .eq(PointsGoods::getIsDeleted, 0)
                        .orderByDesc(PointsGoods::getCreateTime));
        return new PageResult<>(page.getTotal(), safePageNum, safePageSize,
                page.getPages(), page.getRecords());
    }

    @Transactional(rollbackFor = Exception.class)
    public void create(PointsGoods goods) {
        validateGoods(goods);
        goods.setIsDeleted(0);
        if (goods.getStatus() == null) {
            goods.setStatus(1);
        }
        pointsGoodsMapper.insert(goods);
    }

    @Transactional(rollbackFor = Exception.class)
    public void update(PointsGoods goods) {
        if (goods.getId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品ID不能为空");
        }
        PointsGoods existing = pointsGoodsMapper.selectById(goods.getId());
        if (existing == null || Integer.valueOf(1).equals(existing.getIsDeleted())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "兑换商品不存在");
        }
        int goodsType = goods.getGoodsType() != null
                ? goods.getGoodsType()
                : (existing.getGoodsType() != null ? existing.getGoodsType() : 1);
        if (goodsType != 1 && goodsType != 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品类型仅支持 1=实物 / 2=优惠券");
        }
        Long couponId = goods.getCouponId() != null ? goods.getCouponId() : existing.getCouponId();
        if (goodsType == 2) {
            if (couponId == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券类商品必须绑定优惠券");
            }
            Coupon coupon = couponMapper.selectById(couponId);
            if (coupon == null || Integer.valueOf(1).equals(coupon.getIsDeleted())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "绑定的优惠券不存在或已删除");
            }
        } else {
            couponId = null;
        }
        // #19：资料编辑忽略 stock（旧表单快照不再参与库存计算），避免并发兑换后被旧快照加回；
        // 库存调整统一走 adjustStock 的原子增量入口
        LambdaUpdateWrapper<PointsGoods> uw = new LambdaUpdateWrapper<PointsGoods>()
                .set(PointsGoods::getName, goods.getName())
                .set(PointsGoods::getPointsCost, goods.getPointsCost())
                .set(PointsGoods::getImage, goods.getImage())
                .set(PointsGoods::getDescription, goods.getDescription())
                .set(PointsGoods::getStatus, goods.getStatus() != null ? goods.getStatus() : existing.getStatus())
                .set(PointsGoods::getGoodsType, goodsType)
                .set(PointsGoods::getCouponId, couponId)
                .eq(PointsGoods::getId, goods.getId())
                .eq(PointsGoods::getIsDeleted, 0);
        pointsGoodsMapper.update(null, uw);
    }

    /** #19：库存显式原子增减（正数入库、负数出库），不低于 0。 */
    @Transactional(rollbackFor = Exception.class)
    public void adjustStock(Long goodsId, int delta) {
        if (goodsId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品ID不能为空");
        }
        if (delta == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "库存调整值不能为0");
        }
        int updated = pointsGoodsMapper.update(null,
                new LambdaUpdateWrapper<PointsGoods>()
                        .setSql("stock = GREATEST(stock + ({0}), 0)", delta)
                        .eq(PointsGoods::getId, goodsId)
                        .eq(PointsGoods::getIsDeleted, 0));
        if (updated == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "兑换商品不存在");
        }
    }

    /** 软删除。 */
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long goodsId) {
        int updated = pointsGoodsMapper.update(null,
                new LambdaUpdateWrapper<PointsGoods>()
                        .set(PointsGoods::getIsDeleted, 1)
                        .eq(PointsGoods::getId, goodsId)
                        .eq(PointsGoods::getIsDeleted, 0));
        // 第9批 P2：检查影响行数，重复删除/不存在 ID 不再静默成功
        if (updated == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "兑换商品不存在");
        }
    }

    private void validateGoods(PointsGoods g) {
        if (g.getName() == null || g.getName().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品名称不能为空");
        }
        if (g.getName().length() > 100) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品名称最长100字符");
        }
        if (g.getPointsCost() == null || g.getPointsCost() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "所需积分必须大于0");
        }
        if (g.getStock() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "库存不能为空");
        }
        if (g.getStock() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "库存不能为负");
        }
        // 审计修复（P1-12）：image / description 长度校验（对应列 VARCHAR(500)，超长直接写库会 500）
        if (g.getImage() != null && g.getImage().length() > 500) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品图片地址最长500字符");
        }
        // 第9批 P1：图片地址走统一安全校验，禁止 javascript: / 协议相对 URL
        com.pzhu.mall.common.util.ImageUrlValidator.requireSafeImageUrl(g.getImage(), "商品图片");
        if (g.getDescription() != null && g.getDescription().length() > 500) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品描述最长500字符");
        }
        int goodsType = g.getGoodsType() == null ? 1 : g.getGoodsType();
        if (goodsType != 1 && goodsType != 2) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品类型仅支持 1=实物 / 2=优惠券");
        }
        g.setGoodsType(goodsType);
        if (goodsType == 2) {
            if (g.getCouponId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "优惠券类商品必须绑定优惠券");
            }
            Coupon coupon = couponMapper.selectById(g.getCouponId());
            if (coupon == null || Integer.valueOf(1).equals(coupon.getIsDeleted())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "绑定的优惠券不存在或已删除");
            }
        } else {
            g.setCouponId(null);
        }
    }
}
