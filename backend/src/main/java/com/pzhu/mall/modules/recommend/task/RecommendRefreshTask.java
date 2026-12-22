package com.pzhu.mall.modules.recommend.task;

import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.modules.behavior.entity.UserBehavior;
import com.pzhu.mall.modules.recommend.service.RecommendCalculateService;
import com.pzhu.mall.modules.recommend.service.RecommendService;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 推荐结果定时刷新任务。
 *
 * <p>每天凌晨 2 点全量重算推荐结果，并刷新热门商品 Redis 缓存。
 */
@Component
public class RecommendRefreshTask {

    private static final Logger log = LoggerFactory.getLogger(RecommendRefreshTask.class);

    /**
     * 审计修复（P1-6）：全量与增量任务共用同一把互斥锁键。
     * <p>原实现两者各用一把 {@code SET NX} 锁（refresh / incremental），2:00 全量与 2:30 增量
     * 任务可能因执行超时重叠运行，对同一批用户并发重算并互相覆盖推荐结果。</p>
     */
    public static final String TASK_LOCK_KEY = RedisKeyPrefix.RECOMMEND + ":task:lock";

    /** 增量刷新游标分批大小 */
    private static final int BATCH_SIZE = 1000;

    /** 增量刷新最大批次数（1000 × 500 = 50w 行为），防止异常数据导致死循环 */
    private static final int MAX_BATCHES = 500;

    private final RecommendCalculateService recommendCalculateService;

    private final RecommendService recommendService;

    private final StringRedisTemplate stringRedisTemplate;

    private final com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper userBehaviorMapper;

    private final RedissonClient redissonClient;

    /** #22：推荐刷新周期优先读取系统配置 recommend.refresh.hours（默认 24 小时）。 */
    @javax.annotation.Resource
    private com.pzhu.mall.modules.admin.service.SystemConfigService systemConfigService;

    private static final String LAST_REFRESH_KEY = RedisKeyPrefix.RECOMMEND + ":task:last-refresh";

    public RecommendRefreshTask(RecommendCalculateService recommendCalculateService,
                                RecommendService recommendService,
                                StringRedisTemplate stringRedisTemplate,
                                com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper userBehaviorMapper,
                                RedissonClient redissonClient) {
        this.recommendCalculateService = recommendCalculateService;
        this.recommendService = recommendService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.userBehaviorMapper = userBehaviorMapper;
        this.redissonClient = redissonClient;
    }

    /**
     * #22：每小时检查一次是否达到配置的刷新周期（recommend.refresh.hours，默认 24 小时），
     * 达到周期才执行全量刷新，避免原 cron 写死凌晨 2 点导致管理端配置不生效。
     */
    @Scheduled(cron = "0 0 * * * ?")
    public void refresh() {
        if (shouldSkipByConfiguredInterval()) {
            return;
        }
        log.info("[推荐-定时任务] 开始执行推荐结果刷新");
        // 审计修复（P1-6）：改用 Redisson 分布式锁（带持有者标识 + watchdog 续期）
        if (!tryLock()) {
            log.info("[推荐-定时任务] 已有其他实例在执行刷新，本次跳过");
            return;
        }
        try {
            // #25 T-4：全量重算、热门缓存、缓存清理三步独立 try-catch，单步失败不影响后续步骤
            RecommendCalculateService.REFRESH_LOCK.lock();
            try {
                try {
                    recommendCalculateService.calculateForAll();
                } catch (Exception e) {
                    log.error("[推荐-定时任务] 全量重算失败（继续执行后续步骤）", e);
                }
                try {
                    recommendService.cacheHotProducts();
                } catch (Exception e) {
                    log.error("[推荐-定时任务] 热门商品缓存刷新失败（继续执行后续步骤）", e);
                }
            } finally {
                RecommendCalculateService.REFRESH_LOCK.unlock();
            }
            // R-05 修复：全量重算后清理用户推荐 ZSet 缓存（mall:recommend:{userId}），
            // 否则旧缓存最长 24h 陈旧（"准实时"名不副实）。similar/hot 键不在此范围。
            evictUserRecommendCaches();
            markRefreshedNow();
            log.info("[推荐-定时任务] 推荐结果刷新完成");
        } catch (Exception e) {
            log.error("[推荐-定时任务] 推荐结果刷新失败", e);
        } finally {
            unlock();
        }
    }

    /**
     * #22：系统配置刷新周期判定。仅当注入 SystemConfigService 时生效；
     * Redis 不可用时保守返回 false（本次照常刷新），避免故障导致长期不刷新。
     */
    private boolean shouldSkipByConfiguredInterval() {
        if (systemConfigService == null) {
            return false;
        }
        try {
            int hours = systemConfigService.getPositiveInt("recommend.refresh.hours", 24);
            String last = stringRedisTemplate.opsForValue().get(LAST_REFRESH_KEY);
            if (last == null || last.isBlank()) {
                return false;
            }
            long lastMs = Long.parseLong(last.trim());
            return System.currentTimeMillis() - lastMs < hours * 3600_000L;
        } catch (Exception e) {
            log.warn("[推荐-定时任务] 刷新周期配置/上次刷新时间读取失败，本次按默认周期执行", e);
            return false;
        }
    }

    private void markRefreshedNow() {
        try {
            stringRedisTemplate.opsForValue().set(LAST_REFRESH_KEY, String.valueOf(System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("[推荐-定时任务] 写入上次刷新时间失败（不影响本次刷新结果）", e);
        }
    }

    /**
     * 审计修复（P1-6）：Redisson 分布式锁——锁值带持有者（线程）标识，
     * 释放前校验 {@code isHeldByCurrentThread()}，避免原 {@code SET NX + DEL} 实现中
     * "A 实例锁过期后 B 实例删掉 C 实例的锁"以及"执行超时锁提前失效"的并发问题。
     * <p>{@code tryLock(0, -1, SECONDS)}：不等待，租期 -1 交由 watchdog 自动续期。
     * Redis 不可用时降级放行（单实例仍可正常执行）。</p>
     */
    private boolean tryLock() {
        try {
            return redissonClient.getLock(TASK_LOCK_KEY).tryLock(0, -1, TimeUnit.SECONDS);
        } catch (Exception e) {
            // #25 T-5：分布式锁故障必须跳过本轮并告警，避免多实例无锁并发重算
            log.error("[推荐-定时任务] 获取分布式锁失败，跳过本轮刷新", e);
            return false;
        }
    }

    private void unlock() {
        try {
            RLock lock = redissonClient.getLock(TASK_LOCK_KEY);
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("[推荐-定时任务] 释放分布式锁失败（watchdog 到期后自动释放）", e);
        }
    }

    /**
     * F-4 增量刷新：每天 2:30 增量重算"最近 24h 有行为"用户的推荐结果。
     *
     * <p>与 2:00 的全量重算互补：全量保证正确性（R-7 回退兜底），
     * 增量保证准实时性（行为变化后最快次日生效，无需全量重扫）。</p>
     */
    @Scheduled(cron = "0 30 2 * * ?")
    public void refreshIncremental() {
        log.info("[推荐-增量任务] 开始增量重算最近24h活跃用户");
        // 审计修复（P1-6）：与全量任务共用同一把互斥锁
        if (!tryLock()) {
            log.info("[推荐-增量任务] 已有其他实例在执行刷新，本次跳过");
            return;
        }
        try {
            java.time.LocalDateTime since = java.time.LocalDateTime.now().minusHours(24);
            Set<Long> userIds = collectActiveUserIds(since);
            if (userIds.isEmpty()) {
                log.info("[推荐-增量任务] 无活跃用户，跳过");
                return;
            }
            // 第10批 P1：与实时单用户刷新共用本机互斥锁
            RecommendCalculateService.REFRESH_LOCK.lock();
            try {
                recommendCalculateService.calculateForUsers(userIds);
            } finally {
                RecommendCalculateService.REFRESH_LOCK.unlock();
            }
            // 重算后清理用户推荐缓存（统一走 RecommendService，避免重复实现）
            for (Long uid : userIds) {
                try {
                    recommendService.evictUserRecommendCache(uid);
                } catch (Exception e) {
                    log.warn("[推荐-增量任务] 用户={} 缓存清理失败（24h 自动过期兜底）", uid, e);
                }
            }
            log.info("[推荐-增量任务] 增量重算完成，共 {} 个活跃用户", userIds.size());
        } catch (Exception e) {
            log.error("[推荐-增量任务] 执行失败（全量任务次日兜底）", e);
        } finally {
            unlock();
        }
    }

    /**
     * 审计修复（P1-6）：收集最近 24h 活跃用户 ID。
     *
     * <p>原实现 {@code .last("LIMIT 5000")} 直接截断：24h 行为量超过 5000 条时，
     * 靠后的活跃用户永远不会被增量重算（且无序 LIMIT 每次命中的用户集合并不稳定）。
     * 现改为按主键游标分批（{@code id > lastId ORDER BY id ASC LIMIT 1000}），
     * 收集全部活跃用户后去重。</p>
     */
    private Set<Long> collectActiveUserIds(java.time.LocalDateTime since) {
        Set<Long> userIds = new java.util.LinkedHashSet<>();
        long lastId = 0L;
        int batch = 0;
        while (batch < MAX_BATCHES) {
            batch++;
            List<UserBehavior> rows = userBehaviorMapper.selectList(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<UserBehavior>()
                            .select(UserBehavior::getId, UserBehavior::getUserId)
                            .gt(UserBehavior::getId, lastId)
                            .ge(UserBehavior::getCreateTime, since)
                            .in(UserBehavior::getBehaviorType, 1, 2, 3, 4)
                            .orderByAsc(UserBehavior::getId)
                            .last("LIMIT " + BATCH_SIZE));
            if (rows == null || rows.isEmpty()) {
                break;
            }
            for (UserBehavior behavior : rows) {
                if (behavior == null) {
                    continue;
                }
                if (behavior.getId() != null && behavior.getId() > lastId) {
                    lastId = behavior.getId();
                }
                if (behavior.getUserId() != null) {
                    userIds.add(behavior.getUserId());
                }
            }
            if (rows.size() < BATCH_SIZE) {
                break;
            }
        }
        if (batch >= MAX_BATCHES) {
            log.warn("[推荐-增量任务] 游标分批达到上限 {} 批（每批 {} 条），可能仍有活跃用户未被收集",
                    MAX_BATCHES, BATCH_SIZE);
        }
        return userIds;
    }

    /**
     * R-05 修复：遍历并删除用户推荐 ZSet 缓存键。
     * 键格式为 mall:recommend:{userId}，排除 similar:/hot:products 前缀。
     *
     * <p>审计修复（P2）：SCAN 迭代过程中每攒满 {@value #EVICT_BATCH_SIZE} 个用户键即分批
     * unlink（Redis 4+ 异步释放，不阻塞主线程），不再全量聚内存后再一次性大 DEL；
     * unlink 不可用时回退 delete。</p>
     */
    private static final int EVICT_BATCH_SIZE = 300;

    private void evictUserRecommendCaches() {
        try {
            java.util.regex.Pattern userKeyPattern = java.util.regex.Pattern.compile(
                    "^" + java.util.regex.Pattern.quote(RedisKeyPrefix.RECOMMEND) + ":\\d+$");
            // 安全修复：用 SCAN 游标迭代替代 KEYS 全量扫描，避免大 key 空间下阻塞 Redis
            org.springframework.data.redis.core.Cursor<String> cursor = stringRedisTemplate.scan(
                    org.springframework.data.redis.core.ScanOptions.scanOptions()
                            .match(RedisKeyPrefix.RECOMMEND + ":*")
                            .count(500)
                            .build());
            java.util.List<String> batch = new java.util.ArrayList<>(EVICT_BATCH_SIZE);
            int totalDeleted = 0;
            try {
                while (cursor.hasNext()) {
                    String key = cursor.next();
                    // 仅清理用户推荐 ZSet（mall:recommend:{纯数字userId}），排除 similar:/hot:/task:lock: 等其它键
                    if (key != null && userKeyPattern.matcher(key).matches()) {
                        batch.add(key);
                        if (batch.size() >= EVICT_BATCH_SIZE) {
                            totalDeleted += unlinkBatch(batch);
                            batch.clear();
                        }
                    }
                }
                if (!batch.isEmpty()) {
                    totalDeleted += unlinkBatch(batch);
                    batch.clear();
                }
            } finally {
                try {
                    cursor.close();
                } catch (RuntimeException closeEx) {
                    log.debug("[推荐-定时任务] 关闭 SCAN 游标失败", closeEx);
                }
            }
            if (totalDeleted > 0) {
                log.info("[推荐-定时任务] 清理用户推荐缓存 {} 个键（每批{}）", totalDeleted, EVICT_BATCH_SIZE);
            }
        } catch (Exception e) {
            log.warn("[推荐-定时任务] 清理用户推荐缓存失败（可接受，缓存 24h 自动过期）", e);
        }
    }

    /**
     * 分批异步删除（UNLINK）；老版本 Redis 不支持 UNLINK 时回退同步 DELETE。
     *
     * @return 本批删除的键数量
     */
    private int unlinkBatch(List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        // 传副本：调用方随后会 clear() 复用 batch，避免异步/被捕获引用读到空列表
        java.util.List<String> toRemove = new java.util.ArrayList<>(keys);
        try {
            Long removed = stringRedisTemplate.unlink(toRemove);
            return removed != null ? removed.intValue() : keys.size();
        } catch (Exception e) {
            try {
                Long removed = stringRedisTemplate.delete(toRemove);
                return removed != null ? removed.intValue() : keys.size();
            } catch (Exception ex) {
                log.warn("[推荐-定时任务] 分批删除缓存键失败（本批{}个，24h 过期兜底）", keys.size(), ex);
                return 0;
            }
        }
    }
}
