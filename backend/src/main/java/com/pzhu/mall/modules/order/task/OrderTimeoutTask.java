package com.pzhu.mall.modules.order.task;

import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.modules.order.entity.Order;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.order.service.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 订单超时自动取消定时任务。
 */
@Component
public class OrderTimeoutTask {

    private static final Logger log = LoggerFactory.getLogger(OrderTimeoutTask.class);

    /** 防止重复取消的锁过期时间（秒），超过此时间锁自动释放，允许重试 */
    private static final long CANCEL_LOCK_TTL_SECONDS = 120;

    /** 单批扫描条数（与 SQL LIMIT 对应） */
    private static final int BATCH_SIZE = 100;

    /** 单次任务最大批次数：最多扫描 MAX_BATCHES * BATCH_SIZE 条，剩余订单留给下一分钟任务 */
    private static final int MAX_BATCHES = 50;

    @Resource
    private OrderMapper orderMapper;

    @Resource
    private com.pzhu.mall.modules.order.service.OrderService orderService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Value("${mall.order.timeout-minutes:30}")
    private int timeoutMinutes;

    /** #22：管理端系统配置优先，未配置时回退 application.yml 的 @Value 默认值。 */
    @Resource
    private com.pzhu.mall.modules.admin.service.SystemConfigService systemConfigService;

    @Scheduled(cron = "0 * * * * ?")
    public void cancelTimeoutOrders() {
        int effectiveTimeoutMinutes = timeoutMinutes > 0 ? timeoutMinutes : 30;
        if (systemConfigService != null) {
            try {
                effectiveTimeoutMinutes = systemConfigService.getPositiveInt(
                        "order.timeout.minutes", effectiveTimeoutMinutes);
            } catch (Exception e) {
                log.warn("[订单超时] 读取系统配置失败，回退默认值 {} 分钟", effectiveTimeoutMinutes, e);
            }
        }
        // H-9 修复：阈值仅在此处计算一次（原实现 Java 与 SQL 各减一次 timeoutMinutes，
        // 订单在配置超时时间的一半即被取消）
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(effectiveTimeoutMinutes);
        // 审计修复（P0-1）：主键游标分页（id > lastId ORDER BY id ASC），
        // 原实现用同一条"前 100 条"SQL 循环取批：整批订单被 Redis 取消锁跳过（其他实例处理中）
        // 或取消异常时批次不推进、查询结果不变 → 死循环。
        long lastId = 0L;
        int batches = 0;
        while (batches < MAX_BATCHES) {
            batches++;
            List<Order> timeoutOrders = orderMapper.selectTimeoutUnpaidOrdersAfterId(threshold, lastId, BATCH_SIZE);
            if (timeoutOrders == null || timeoutOrders.isEmpty()) {
                break;
            }
            for (Order order : timeoutOrders) {
                Long orderId = order.getId();
                if (orderId != null && orderId > lastId) {
                    // 游标推进：无论本单被锁跳过还是取消失败，都不再重复扫描
                    lastId = orderId;
                }
                try {
                    // 第10批 P1：Redis 抖动/不可用仅影响本单，不得中断整批超时关单
                    // 使用 Redis SET NX 作幂等标记，避免同一订单被多个实例重复取消
                    String cancelKey = RedisKeyPrefix.ORDER + ":cancel:lock:" + orderId;
                    Boolean alreadyCancelling = stringRedisTemplate.opsForValue()
                            .setIfAbsent(cancelKey, "1", CANCEL_LOCK_TTL_SECONDS, TimeUnit.SECONDS);
                    if (alreadyCancelling == null || !alreadyCancelling) {
                        // 其他实例正在处理或已完成，跳过
                        continue;
                    }
                    // H-16 修复：任务线程无登录上下文，使用系统级取消入口（不做用户归属校验，幂等跳过）
                    orderService.cancelOrderBySystem(orderId);
                } catch (Exception e) {
                    log.error("Failed to cancel timeout order: {}", orderId, e);
                }
                // 不主动删除 cancelKey (TTL 到期自动释放，防止任务异常中断后锁永久持有)
            }
            // 本批不足一批说明已扫描完
            if (timeoutOrders.size() < BATCH_SIZE) {
                break;
            }
        }
        if (batches >= MAX_BATCHES) {
            log.warn("[订单超时] 已达最大批次数上限 {}（每批 {} 条），剩余订单由下一分钟任务继续处理",
                    MAX_BATCHES, BATCH_SIZE);
        }
    }
}
