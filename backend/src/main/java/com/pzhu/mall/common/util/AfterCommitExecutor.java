package com.pzhu.mall.common.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 事务提交后执行器（审计修复 P1-4）。
 *
 * <p>问题：{@code @Transactional} 方法内在提交前清理 Redis 缓存（账号角色缓存、库存预扣 key），
 * 存在两类竞态：
 * <ol>
 *   <li>缓存先失效、事务随后回滚 → 缓存被清但数据未变（缓存穿透/抖动）；</li>
 *   <li>缓存先失效、事务尚未提交 → 并发请求读到旧数据并回填缓存 → 缓存长期陈旧
 *       （库存 key 尤其危险：回填的旧库存可导致超卖或误报库存不足）。</li>
 * </ol>
 *
 * <p>改为注册 {@code afterCommit} 回调：仅在事务真正提交后执行；事务回滚时缓存保持不变，
 * 语义与数据一致。无活跃事务（同步未开启）时直接执行，保持既有行为。</p>
 *
 * <p>回调内异常一律吞掉并记 warn：此时 DB 已提交，抛出异常会把成功的写操作变成 500 响应，
 * 且缓存均有 TTL 兜底。</p>
 */
public final class AfterCommitExecutor {

    private static final Logger log = LoggerFactory.getLogger(AfterCommitExecutor.class);

    private AfterCommitExecutor() {
    }

    /**
     * 在事务提交后执行 action；无活跃事务时立即执行。
     *
     * @param action 待执行动作（通常是缓存失效）
     * @param tag    日志标识，便于定位失败点
     */
    public static void run(Runnable action, String tag) {
        if (action == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    safeRun(action, tag);
                }
            });
        } else {
            safeRun(action, tag);
        }
    }

    private static void safeRun(Runnable action, String tag) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("[事务提交后] 执行失败（缓存有 TTL 兜底）: {}", tag, e);
        }
    }
}
