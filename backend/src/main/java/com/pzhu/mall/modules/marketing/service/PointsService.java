package com.pzhu.mall.modules.marketing.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.modules.user.entity.User;
import com.pzhu.mall.modules.user.mapper.UserMapper;
import com.pzhu.mall.modules.marketing.entity.PointsRecord;
import com.pzhu.mall.modules.marketing.mapper.PointsRecordMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 积分服务。
 */
@Service
public class PointsService {

    private static final Logger log = LoggerFactory.getLogger(PointsService.class);

    @Resource
    private UserMapper userMapper;

    @Resource
private PointsRecordMapper pointsRecordMapper;

    /** 第6批 P1-8：积分过期清理分布式锁（多实例/定时任务并发时防止同一批记录双扣）。 */
    @Resource
    private org.redisson.api.RedissonClient redissonClient;

    private static final String EXPIRE_LOCK_KEY = "mall:points:expire:lock";

    /**
     * 计算积分可抵扣额度。
     * 规则：min(points/100, goodsAmount*0.5)，向下取整到分。
     *
     * @return [0]=可抵扣金额, [1]=所需积分
     */
    public BigDecimal[] calculateDeduct(Long userId, BigDecimal goodsAmount) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            return new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO};
        }
        // 安全修复：负数积分/负数金额钳制为 0，防止出现负抵扣（反向增加实付或负积分流水）
        int points = user.getPoints() != null ? Math.max(user.getPoints(), 0) : 0;
        BigDecimal safeAmount = goodsAmount != null && goodsAmount.compareTo(BigDecimal.ZERO) > 0
                ? goodsAmount : BigDecimal.ZERO;
        BigDecimal byPoints = new BigDecimal(points).divide(new BigDecimal(100), 2, RoundingMode.DOWN);
        // 审计修复（P1-12）：金额上限同样按"分"向下取整，避免 3 位小数穿透到订单金额与积分反算
        BigDecimal byAmount = safeAmount.multiply(new BigDecimal("0.5")).setScale(2, RoundingMode.DOWN);
        BigDecimal deduct = byPoints.min(byAmount);
        if (deduct.compareTo(BigDecimal.ZERO) < 0) {
            deduct = BigDecimal.ZERO;
        }
        int pointsNeeded = deduct.multiply(new BigDecimal(100)).intValue();
        return new BigDecimal[]{deduct, new BigDecimal(pointsNeeded)};
    }

    /**
     * 下单时扣除积分（原子更新防并发）。
     * <p>使用 {@code UPDATE user SET points = points - ? WHERE id = ? AND points >= ?}
     * 原子操作，防止并发扣减导致积分变为负数。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void settleDeduct(Long userId, int pointsUsed, Long orderId) {
        if (pointsUsed <= 0) return;

        // 原子扣减：points = points - pointsUsed，仅当 points >= pointsUsed 时成功
        int updated = userMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.pzhu.mall.modules.user.entity.User>()
                        .setSql("points = points - {0}", pointsUsed)
                        .eq(com.pzhu.mall.modules.user.entity.User::getId, userId)
                        .ge(com.pzhu.mall.modules.user.entity.User::getPoints, pointsUsed)
        );
        if (updated == 0) {
            // 用户不存在也按参数/积分不足拦截，禁止静默跳过导致未扣积分却记流水或订单白嫖
            throw new BusinessException(ErrorCode.PARAM_ERROR, "积分不足，无法抵扣");
        }

        PointsRecord record = new PointsRecord();
        record.setUserId(userId);
        record.setChangeAmount(-pointsUsed);
        record.setActualDeduct(-pointsUsed);
        record.setType(2); // 订单抵扣
        record.setRelatedOrderId(orderId);
        record.setCreateTime(LocalDateTime.now());
        pointsRecordMapper.insert(record);
        log.info("[积分] 用户={} 订单={} 抵扣积分={}", userId, orderId, pointsUsed);
    }

    /**
     * 支付成功后发放积分（按实付金额 1:1，原子 UPDATE 防并发丢失）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void settleEarn(Long orderId, Long userId, BigDecimal payAmount) {
        // M9 修复：ROUND_DOWN → HALF_UP，对用户更公平
        int points = payAmount.setScale(0, BigDecimal.ROUND_HALF_UP).intValue();
        if (points <= 0) return;

        // C3 修复：原子 UPDATE 替代读-改-写，防止并发丢失
        userMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                        .setSql("points = points + {0}", points)
                        .eq(User::getId, userId)
        );

        PointsRecord record = new PointsRecord();
        record.setUserId(userId);
        record.setChangeAmount(points);
        record.setActualDeduct(points);
        record.setType(1); // 下单获取
        record.setRelatedOrderId(orderId);
        // C-2：下单获取积分 365 天有效期（简化 FIFO：过期时按"获取量总和"近似扣减）
        record.setExpireTime(LocalDateTime.now().plusDays(365));
        record.setCreateTime(LocalDateTime.now());
        pointsRecordMapper.insert(record);
        log.info("[积分] 用户={} 订单={} 获得积分={}", userId, orderId, points);
    }

    /**
     * 退款时扣回积分（原子 UPDATE 防并发丢失）。
     * <p>审计修复（P0-11）：新增 {@code related_order_id + type=3} 幂等守卫，并在扣回后把原
     * {@code type=1} 获取记录标记 {@code expired=1}——否则积分到期任务会二次扣分；
     * 同时由唯一索引 {@code uk_order_type(related_order_id, type)} + DuplicateKeyException
     * 兜底并发双扣。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void clawback(Long orderId) {
        // 幂等守卫：同一订单已存在 type=3 扣回流水时直接跳过（防重复审核 / 并发双扣）
        Long clawed = pointsRecordMapper.selectCount(
                new LambdaQueryWrapper<PointsRecord>()
                        .eq(PointsRecord::getRelatedOrderId, orderId)
                        .eq(PointsRecord::getType, 3)
        );
        if (clawed != null && clawed > 0) {
            log.info("[积分] 订单={} 已扣回过积分，幂等跳过", orderId);
            return;
        }
        // F-11 修复：锁定读取 type=1 获取记录（FOR UPDATE），与积分过期清理的 CAS 占位
        // 在同一行串行化；锁内复查 type=3 流水与 expired 状态，均为最新已提交值。
        List<PointsRecord> records = pointsRecordMapper.selectByOrderIdAndTypeForUpdate(orderId, 1);
        if (records == null || records.isEmpty()) return;
        PointsRecord record = records.get(0);
        int clawbackAmount = record.getChangeAmount() != null ? record.getChangeAmount() : 0;
        if (clawbackAmount <= 0) return;
        List<PointsRecord> clawedRecords = pointsRecordMapper.selectByOrderIdAndTypeForUpdate(orderId, 3);
        if (clawedRecords != null && !clawedRecords.isEmpty()) {
            log.info("[积分] 订单={} 已扣回过积分，幂等跳过", orderId);
            return;
        }
        // F-11 修复：获取记录已被过期任务清理（expired=1 且无 type=3 流水）时，
        // 积分已由过期扣减完成，本次只补记 type=3 扣回流水对账，不再重复扣减用户积分。
        boolean clearedByExpiry = Integer.valueOf(1).equals(record.getExpired());
        if (!clearedByExpiry) {
            // 安全修复：退款扣回不再因积分不足而静默放弃（此前用户可通过花掉积分逃避扣回），
            // 改为原子扣减并允许积分变为负数（欠账），后续获得积分时自动冲抵，同时始终记录 type=3 流水保证账实一致
            int updated = userMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                            .setSql("points = points - {0}", clawbackAmount)
                            .eq(User::getId, record.getUserId())
            );
            if (updated == 0) {
                log.warn("[积分] 扣回失败：用户不存在 userId={} amount={}", record.getUserId(), clawbackAmount);
                return;
            }
        }

        PointsRecord clawback = new PointsRecord();
        clawback.setUserId(record.getUserId());
        clawback.setChangeAmount(-clawbackAmount);
        // #13 H1：已由过期清理的积分不再真实扣减余额，实际扣减记 0，仅保留业务对账金额
        clawback.setActualDeduct(clearedByExpiry ? 0 : -clawbackAmount);
        clawback.setType(3); // 兑换/扣回
        clawback.setRelatedOrderId(orderId);
        clawback.setCreateTime(LocalDateTime.now());
        try {
            pointsRecordMapper.insert(clawback);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // 并发下另一事务已写入 type=3 扣回流水：必须抛出以回滚本事务的积分扣减，避免双扣
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该订单积分已扣回，请勿重复操作");
        }
        // 审计修复（P0-11）：原 type=1 获取记录标记 expired=1，避免到期任务二次扣分
        pointsRecordMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<PointsRecord>()
                        .set(PointsRecord::getExpired, 1)
                        .eq(PointsRecord::getId, record.getId())
        );
        log.info("[积分] 订单={} 退款扣回积分={} 用户={} 已过期清理={}",
                orderId, clawbackAmount, record.getUserId(), clearedByExpiry);
    }

    /**
     * H-5 修复：返还下单时抵扣的积分（type=2 记录）。
     * <p>用于取消未支付订单、退款审核通过两个场景。原 {@link #clawback(Long)} 仅处理
     * type=1（下单获取）记录，未支付订单取消时抵扣的积分无人返还，造成积分永久丢失。</p>
     * <p>幂等设计：同一订单已存在 type=4（取消/退款返还）记录时直接跳过，
     * 防止重复取消、重复审核等场景下积分被多次返还。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void refundDeduct(Long orderId) {
        // 幂等守卫：已返还过则跳过
        Long returned = pointsRecordMapper.selectCount(
                new LambdaQueryWrapper<PointsRecord>()
                        .eq(PointsRecord::getRelatedOrderId, orderId)
                        .eq(PointsRecord::getType, 4)
        );
        if (returned != null && returned > 0) {
            return;
        }

        List<PointsRecord> records = pointsRecordMapper.selectList(
                new LambdaQueryWrapper<PointsRecord>()
                        .eq(PointsRecord::getRelatedOrderId, orderId)
                        .eq(PointsRecord::getType, 2)
                        .last("LIMIT 1")
        );
        if (records.isEmpty()) return;
        PointsRecord record = records.get(0);
        // 抵扣流水的 changeAmount 记为负数，取绝对值返还
        int amount = Math.abs(record.getChangeAmount() != null ? record.getChangeAmount() : 0);
        if (amount <= 0) return;

        // 原子返还：points = points + amount（返还不会为负，无需下限守卫）
        userMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                        .setSql("points = points + {0}", amount)
                        .eq(User::getId, record.getUserId())
        );

        PointsRecord refund = new PointsRecord();
        refund.setUserId(record.getUserId());
        refund.setChangeAmount(amount);
        refund.setActualDeduct(amount);
        refund.setType(4); // 取消/退款返还（H-5 修复新增类型）
        refund.setRelatedOrderId(orderId);
        refund.setCreateTime(LocalDateTime.now());
        try {
            pointsRecordMapper.insert(refund);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // 审计修复（P0-11）：唯一索引 uk_order_type(related_order_id, type) 兜底并发双倍返还；
            // 抛出以回滚本事务已执行的积分返还，避免重复加分
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该订单抵扣积分已返还，请勿重复操作");
        }
        log.info("[积分] 订单={} 取消/退款返还抵扣积分={} 用户={}", orderId, amount, record.getUserId());
    }

    /**
     * 第6批 P0-4：行级/部分退款的积分扣回（按本次累计退款占比分摊，按订单聚合、目标值幂等）。
     *
     * <p>与 {@link #clawback(Long)} 的差异：部分退款时按 {@code ratio} 计算"累计应扣回目标值"，
     * 与已记录的 type=3 扣回流水比较后只扣差额（重复调用或同一退款单重放时 delta=0 天然幂等）；
     * 订单最终全部退完时 {@code finalSettle=true} 一次性补齐到全额并标记原获取流水 expired=1。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void clawbackForRefund(Long orderId, BigDecimal ratio, boolean finalSettle) {
        if (orderId == null) return;
        // F-11 修复：锁定读取 type=1 获取记录（FOR UPDATE），与积分过期清理的 CAS 占位
        // 在同一行串行化；随后 type=3 流水同样锁定读，保证目标值比较基于最新已提交状态。
        List<PointsRecord> records = pointsRecordMapper.selectByOrderIdAndTypeForUpdate(orderId, 1);
        if (records == null || records.isEmpty()) return;
        PointsRecord record = records.get(0);
        int total = record.getChangeAmount() != null ? record.getChangeAmount() : 0;
        if (total <= 0) return;
        int target = finalSettle ? total : proportional(total, ratio);
        if (target <= 0 && !finalSettle) return;

        List<PointsRecord> existings = pointsRecordMapper.selectByOrderIdAndTypeForUpdate(orderId, 3);
        PointsRecord existing = (existings == null || existings.isEmpty()) ? null : existings.get(0);
        int already = existing != null && existing.getChangeAmount() != null
                ? Math.abs(existing.getChangeAmount()) : 0;
        // 第8批：若获取记录已被到期任务清理（expired=1），剩余积分已通过过期扣减完成，
        // 后续退款只更新扣回流水余额，不再重复扣减用户积分
        boolean clearedByExpiry = Integer.valueOf(1).equals(record.getExpired());
        int delta = clearedByExpiry ? 0 : target - already;
        if (!clearedByExpiry && delta > 0) {
            int updated = userMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                            .setSql("points = points - {0}", delta)
                            .eq(User::getId, record.getUserId())
            );
            if (updated == 0) {
                log.warn("[积分] 部分退款扣回失败：用户不存在 userId={} amount={}", record.getUserId(), delta);
                return;
            }
        }
        // 第9批 P1：即使获取记录已被过期任务清理（不再重复扣用户积分），
        // 仍需补齐或更新 type=3 扣回流水，保证退款对账余额完整
        if (target > already) {
            // #13 H1：实际扣减金额独立记账；若已过期清理则保持原实际扣减（新流水为 0）
            int actualAfter = -target;
            if (clearedByExpiry) {
                int priorActual = existing != null && existing.getActualDeduct() != null
                        ? existing.getActualDeduct() : 0;
                actualAfter = priorActual;
            }
            if (existing != null) {
                pointsRecordMapper.update(null,
                        new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<PointsRecord>()
                                .set(PointsRecord::getChangeAmount, -target)
                                .set(PointsRecord::getActualDeduct, actualAfter)
                                .eq(PointsRecord::getId, existing.getId())
                );
            } else {
                PointsRecord clawback = new PointsRecord();
                clawback.setUserId(record.getUserId());
                clawback.setChangeAmount(-target);
                clawback.setActualDeduct(clearedByExpiry ? 0 : -target);
                clawback.setType(3);
                clawback.setRelatedOrderId(orderId);
                clawback.setCreateTime(LocalDateTime.now());
                try {
                    pointsRecordMapper.insert(clawback);
                } catch (org.springframework.dao.DuplicateKeyException e) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "该订单积分已扣回，请勿重复操作");
                }
            }
            log.info("[积分] 订单={} 部分退款扣回积分增量={} 累计={} 用户={} 已过期清理={}",
                    orderId, delta, target, record.getUserId(), clearedByExpiry);
        }
        if (finalSettle) {
            pointsRecordMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<PointsRecord>()
                            .set(PointsRecord::getExpired, 1)
                            .eq(PointsRecord::getId, record.getId())
            );
        }
    }

    /**
     * 第6批 P0-4：行级/部分退款的抵扣积分返还（按本次累计退款占比分摊，按订单聚合、目标值幂等）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void refundDeductForRefund(Long orderId, BigDecimal ratio, boolean finalSettle) {
        if (orderId == null) return;
        List<PointsRecord> records = pointsRecordMapper.selectList(
                new LambdaQueryWrapper<PointsRecord>()
                        .eq(PointsRecord::getRelatedOrderId, orderId)
                        .eq(PointsRecord::getType, 2)
                        .last("LIMIT 1")
        );
        if (records == null || records.isEmpty()) return;
        PointsRecord record = records.get(0);
        int total = Math.abs(record.getChangeAmount() != null ? record.getChangeAmount() : 0);
        if (total <= 0) return;
        int target = finalSettle ? total : proportional(total, ratio);
        if (target <= 0 && !finalSettle) return;

        List<PointsRecord> existings = pointsRecordMapper.selectList(
                new LambdaQueryWrapper<PointsRecord>()
                        .eq(PointsRecord::getRelatedOrderId, orderId)
                        .eq(PointsRecord::getType, 4)
                        .last("LIMIT 1")
        );
        PointsRecord existing = (existings == null || existings.isEmpty()) ? null : existings.get(0);
        int already = existing != null && existing.getChangeAmount() != null
                ? Math.max(existing.getChangeAmount(), 0) : 0;
        int delta = target - already;
        if (delta > 0) {
            userMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                            .setSql("points = points + {0}", delta)
                            .eq(User::getId, record.getUserId())
            );
            if (existing != null) {
                pointsRecordMapper.update(null,
                        new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<PointsRecord>()
                                .set(PointsRecord::getChangeAmount, target)
                                .set(PointsRecord::getActualDeduct, target)
                                .eq(PointsRecord::getId, existing.getId())
                );
            } else {
                PointsRecord refund = new PointsRecord();
                refund.setUserId(record.getUserId());
                refund.setChangeAmount(target);
                refund.setActualDeduct(target);
                refund.setType(4);
                refund.setRelatedOrderId(orderId);
                refund.setCreateTime(LocalDateTime.now());
                try {
                    pointsRecordMapper.insert(refund);
                } catch (org.springframework.dao.DuplicateKeyException e) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "该订单抵扣积分已返还，请勿重复操作");
                }
            }
            log.info("[积分] 订单={} 部分退款返还抵扣积分增量={} 累计={} 用户={}",
                    orderId, delta, target, record.getUserId());
        }
    }

    private int proportional(int total, BigDecimal ratio) {
        if (ratio == null || ratio.compareTo(BigDecimal.ZERO) <= 0) {
            return 0;
        }
        if (ratio.compareTo(BigDecimal.ONE) >= 0) {
            return total;
        }
        int value = BigDecimal.valueOf(total).multiply(ratio)
                .setScale(0, RoundingMode.HALF_UP).intValue();
        if (value < 0) return 0;
        return Math.min(value, total);
    }

    /**
     * 查询积分变动流水（分页，使用 MyBatis-Plus selectPage 避免 OOM）。
     */
    public Page<PointsRecord> listRecords(Long userId, int pageNum, int pageSize) {
        // 审计修复（P1-13）：分页参数钳制，pageNum<1 归 1、pageSize 超出 [1,100] 归边界，防全表扫描
        int safePageNum = Math.max(1, pageNum);
        int safePageSize = Math.min(100, Math.max(1, pageSize));
        Page<PointsRecord> page = new Page<>(safePageNum, safePageSize);
        LambdaQueryWrapper<PointsRecord> qw = new LambdaQueryWrapper<>();
        qw.eq(PointsRecord::getUserId, userId)
          .orderByDesc(PointsRecord::getCreateTime);
        return pointsRecordMapper.selectPage(page, qw);
    }

    // ==================== C-2 积分有效期 ====================

    /** 积分有效期（天）：下单获取的积分 365 天后过期。 */
    public static final int POINTS_VALID_DAYS = 365;

    /**
     * 获取即将过期积分（30 天内到期，type=1 获取记录之和），供前端"即将过期"提示。
     */
    public int getExpiringPoints(Long userId) {
        LocalDateTime now = LocalDateTime.now();
        List<PointsRecord> records = pointsRecordMapper.selectList(
                new LambdaQueryWrapper<PointsRecord>()
                        .eq(PointsRecord::getUserId, userId)
                        .eq(PointsRecord::getType, 1)
                        // 第7批 P2-5：排除已过期/已退款扣回的记录
                        .eq(PointsRecord::getExpired, 0)
                        .isNotNull(PointsRecord::getExpireTime)
                        .le(PointsRecord::getExpireTime, now.plusDays(30))
                        .ge(PointsRecord::getExpireTime, now));
        // #25 L-8：按订单扣减部分退款已扣回的积分（type=3），避免提示量高于实际可用
        Map<Long, Integer> clawedByOrder = new java.util.HashMap<>();
        List<PointsRecord> clawbacks = pointsRecordMapper.selectList(
                new LambdaQueryWrapper<PointsRecord>()
                        .eq(PointsRecord::getUserId, userId)
                        .eq(PointsRecord::getType, 3)
                        .isNotNull(PointsRecord::getRelatedOrderId));
        if (clawbacks != null) {
            for (PointsRecord c : clawbacks) {
                int amt = c.getChangeAmount() != null ? Math.abs(c.getChangeAmount()) : 0;
                clawedByOrder.merge(c.getRelatedOrderId(), amt, Integer::sum);
            }
        }
        int total = 0;
        for (PointsRecord r : records) {
            int original = r.getChangeAmount() != null ? Math.max(r.getChangeAmount(), 0) : 0;
            int amt = original;
            if (r.getRelatedOrderId() != null) {
                int clawed = clawedByOrder.getOrDefault(r.getRelatedOrderId(), 0);
                amt = Math.max(0, original - clawed);
                clawedByOrder.put(r.getRelatedOrderId(), Math.max(0, clawed - original));
            }
            total += amt;
        }
        return total;
    }

    /**
     * C-2 定时任务：清理过期积分（每日 03:00）。
     *
     * <p>简化 FIFO：将"已过期获取记录"（expired=0 且 expire_time<now）按用户汇总，
     * 从用户积分中扣减（GREATEST 不低于 0），随后将记录标记 expired=1（幂等，防重复扣减清掉新积分）。
     * 真实 FIFO 需记录"消耗映射"，毕设场景采用近似实现并文档声明。</p>
     */
    @org.springframework.scheduling.annotation.Scheduled(cron = "0 0 3 * * ?")
    @Transactional(rollbackFor = Exception.class)
    public void expirePoints() {
        // 第6批 P1-8：入口加 Redisson 分布式锁，释放前校验 isHeldByCurrentThread，
        // 防止多实例/任务重入同时扫描同一批过期记录造成并发双扣
        org.redisson.api.RLock lock = null;
        boolean locked = false;
        if (redissonClient != null) {
            try {
                lock = redissonClient.getLock(EXPIRE_LOCK_KEY);
                locked = lock.tryLock(0, -1, java.util.concurrent.TimeUnit.SECONDS);
                if (!locked) {
                    log.info("[积分-过期] 已有实例在执行过期清理，本次跳过");
                    return;
                }
            } catch (Exception e) {
                log.warn("[积分-过期] 获取分布式锁失败，降级本机继续执行", e);
                lock = null;
                locked = false;
            }
        }
        try {
            doExpirePoints();
        } finally {
            if (locked && lock != null) {
                final org.redisson.api.RLock heldLock = lock;
                Runnable unlocker = () -> {
                    try {
                        if (heldLock.isHeldByCurrentThread()) {
                            heldLock.unlock();
                        }
                    } catch (Exception e) {
                        log.warn("[积分-过期] 释放分布式锁失败（watchdog 到期自动释放）", e);
                    }
                };
                // 事务提交/回滚后再释放锁，避免锁提前释放被另一实例读到未过期数据重复扣减
                if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                    org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                            new UnlockOnCompletion(unlocker));
                } else {
                    unlocker.run();
                }
            }
        }
    }

    private void doExpirePoints() {
        LocalDateTime now = LocalDateTime.now();
        // 查所有已过期且未清理的获取记录
        List<PointsRecord> expired = pointsRecordMapper.selectList(
                new LambdaQueryWrapper<PointsRecord>()
                        .eq(PointsRecord::getType, 1)
                        .eq(PointsRecord::getExpired, 0)
                        .isNotNull(PointsRecord::getExpireTime)
                        .lt(PointsRecord::getExpireTime, now));
        if (expired == null || expired.isEmpty()) {
            return;
        }
        // 第6批 P1-8：先逐条原子占位（UPDATE ... WHERE id=? AND expired=0），仅对实际抢占成功
        // 的记录汇总扣减 user.points，彻底消除并发下同一记录被双扣的窗口。
        // F-11 修复：退款扣回路径已改为对 type=1 行 SELECT ... FOR UPDATE，与此处 CAS 占位
        // 在同一行串行化——扣回先行时本 CAS 等其提交后因 expired=1 而落空；本任务先行时
        // 扣回的锁定读等本事务提交后读到 expired=1，只补记流水不再重复扣减。
        java.util.Map<Long, Integer> expiredByUser = new java.util.HashMap<>();
        for (PointsRecord r : expired) {
            int claimed = pointsRecordMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<PointsRecord>()
                            .set(PointsRecord::getExpired, 1)
                            .eq(PointsRecord::getId, r.getId())
                            .eq(PointsRecord::getExpired, 0));
            if (claimed <= 0) {
                continue;
            }
            int amount = r.getChangeAmount() != null ? Math.max(r.getChangeAmount(), 0) : 0;
            // 第8批：部分退款已通过 type=3 扣回的积分不能再被到期任务重复过期扣减
            if (amount > 0 && r.getRelatedOrderId() != null) {
                int clawed = pointsRecordMapper.sumClawbackByOrderId(r.getRelatedOrderId());
                amount = Math.max(0, amount - Math.max(0, clawed));
            }
            if (amount > 0 && r.getUserId() != null) {
                expiredByUser.merge(r.getUserId(), amount, Integer::sum);
            }
        }
        int cleared = 0;
        for (java.util.Map.Entry<Long, Integer> e : expiredByUser.entrySet()) {
            int updated = userMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                            .setSql("points = GREATEST(points - {0}, 0)", e.getValue())
                            .eq(User::getId, e.getKey())
                            // 审计修复（P1-12）：仅扣正余额用户，余额 ≤0 时不产生无效更新与虚假"已清理"统计
                            .gt(User::getPoints, 0));
            if (updated > 0) {
                cleared += e.getValue();
            }
        }
        log.info("[积分-过期] 清理 {} 个用户过期积分，累计 {} 分", expiredByUser.size(), cleared);
    }

    /** 事务完成（提交或回滚）后执行解锁动作的同步回调（静态类，避免匿名内部类持有外层引用）。 */
    private static final class UnlockOnCompletion
            implements org.springframework.transaction.support.TransactionSynchronization {

        private final Runnable unlocker;

        private UnlockOnCompletion(Runnable unlocker) {
            this.unlocker = unlocker;
        }

        @Override
        public void afterCompletion(int status) {
            unlocker.run();
        }
    }
}
