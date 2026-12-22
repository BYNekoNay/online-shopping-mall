package com.pzhu.mall.modules.statistics.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.modules.statistics.service.MerchantStatisticsService;
import com.pzhu.mall.modules.statistics.service.PlatformStatisticsService;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 数据统计定时预计算任务（每日凌晨执行）。
 * <p>
 * 将前一日/累计指标预计算并写入缓存，避免看板接口实时聚合明细表。
 */
@Component
public class StatisticsSnapshotTask {

    private static final Logger log = LoggerFactory.getLogger(StatisticsSnapshotTask.class);

    /** 平台看板快照缓存键 */
    public static final String DASHBOARD_CACHE_KEY = RedisKeyPrefix.STATISTICS + ":platform:dashboard";

    /** #25 T-3：平台看板快照生成时间缓存键（epoch millis），供管理端看板读取展示 */
    public static final String DASHBOARD_CACHE_TIME_KEY = RedisKeyPrefix.STATISTICS + ":platform:dashboard:computedAt";

    /** 快照 TTL：25 小时，覆盖到次日 1:00 的下一次预计算并留 1 小时重叠 */
    private static final Duration SNAPSHOT_TTL = Duration.ofHours(25);

    /** 审计修复（P1-6）：Redisson 分布式锁键 */
    private static final String TASK_LOCK_KEY = RedisKeyPrefix.STATISTICS + ":task:lock:platform";

    private final PlatformStatisticsService platformStatisticsService;
    private final MerchantStatisticsService merchantStatisticsService;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redissonClient;
    private final ObjectMapper objectMapper;

    public StatisticsSnapshotTask(PlatformStatisticsService platformStatisticsService,
                                  MerchantStatisticsService merchantStatisticsService,
                                  StringRedisTemplate stringRedisTemplate,
                                  RedissonClient redissonClient,
                                  ObjectMapper objectMapper) {
        this.platformStatisticsService = platformStatisticsService;
        this.merchantStatisticsService = merchantStatisticsService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.redissonClient = redissonClient;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * 每日凌晨 1:00 预计算平台看板指标。
     *
     * <p>M-14 修复：原实现仅打日志不落缓存，预计算形同虚设；现将快照 JSON 写入 Redis，
     * 供监控/降级场景消费（实时看板接口仍走实时聚合，保证"今日"类指标准确）。
     */
    @Scheduled(cron = "0 0 1 * * ?")
    public void preComputePlatformDashboard() {
        log.info("[统计任务] 开始预计算平台看板指标");
        // 审计修复（P1-6）：改用 Redisson 分布式锁（带持有者标识 + watchdog 续期），
        // 原 SET NX + DEL 实现无法识别持有者，可能误删其他实例的锁
        if (!tryLock()) {
            log.info("[统计任务] 已有其他实例在执行平台看板预计算，本次跳过");
            return;
        }
        try {
            var data = platformStatisticsService.getDashboard();
            String json = objectMapper.writeValueAsString(data);
            stringRedisTemplate.opsForValue().set(DASHBOARD_CACHE_KEY, json, SNAPSHOT_TTL);
            stringRedisTemplate.opsForValue().set(DASHBOARD_CACHE_TIME_KEY,
                    String.valueOf(System.currentTimeMillis()), SNAPSHOT_TTL);
            log.info("[统计任务] 平台看板预计算完成并写入缓存: key={}, GMV={}, 订单数={}",
                    DASHBOARD_CACHE_KEY, data.get("gmv"), data.get("orderCount"));
        } catch (Exception e) {
            log.error("[统计任务] 平台看板预计算失败", e);
        } finally {
            unlock();
        }
    }

    /** 审计修复（P1-6）：tryLock(0, -1) —— 不等待 + watchdog 自动续期；Redis 异常时降级放行 */
    private boolean tryLock() {
        try {
            return redissonClient.getLock(TASK_LOCK_KEY).tryLock(0, -1, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("[统计任务] 获取分布式锁失败，降级本机继续执行", e);
            return true;
        }
    }

    private void unlock() {
        try {
            RLock lock = redissonClient.getLock(TASK_LOCK_KEY);
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("[统计任务] 释放分布式锁失败（watchdog 到期后自动释放）", e);
        }
    }

    @javax.annotation.Resource
    private com.pzhu.mall.modules.shop.mapper.ShopMapper shopMapper;

    /**
     * 每日凌晨 1:30 预计算各商家销售统计（近期30天）。
     */
    @Scheduled(cron = "0 30 1 * * ?")
    public void preComputeMerchantStatistics() {
        log.info("[统计任务] 开始预计算商家销售统计");
        if (shopMapper == null || merchantStatisticsService == null) {
            log.info("[统计任务] 商家统计依赖未就绪，跳过");
            return;
        }
        try {
            var shops = shopMapper.selectList(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<
                            com.pzhu.mall.modules.shop.entity.Shop>()
                            .eq(com.pzhu.mall.modules.shop.entity.Shop::getStatus, 1));
            if (shops == null || shops.isEmpty()) {
                log.info("[统计任务] 无营业店铺，跳过商家统计预计算");
                return;
            }
            java.time.LocalDate end = java.time.LocalDate.now();
            java.time.LocalDate start = end.minusDays(29);
            int written = 0;
            for (var shop : shops) {
                try {
                    var stats = merchantStatisticsService.getSalesStatistics(
                            shop.getId(), start, end, "day");
                    String key = RedisKeyPrefix.STATISTICS + ":merchant:" + shop.getId();
                    stringRedisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(stats), SNAPSHOT_TTL);
                    written++;
                } catch (Exception e) {
                    log.warn("[统计任务] 商家 {} 统计快照失败（不影响其他商家）", shop.getId(), e);
                }
            }
            log.info("[统计任务] 商家销售统计预计算完成，店铺数={}", written);
        } catch (Exception e) {
            log.error("[统计任务] 商家统计预计算失败", e);
        }
    }
}
