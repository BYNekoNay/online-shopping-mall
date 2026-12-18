package com.pzhu.mall.modules.order.component;

import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/**
 * Redis 库存预扣减与归还服务。
 * <p>
 * 策略要点：
 * <ul>
 *   <li>库存 key（stock:{skuId}）永不过期，避免 Redis 重启后出现超卖。</li>
 *   <li>通过数据库原子 SQL（UPDATE ... WHERE stock >= ?）做最终一致性校验。</li>
 *   <li>首次使用时从数据库 sku.stock 加载初始值写入 Redis。</li>
 *   <li>低库存预警阈值：当 Redis 预扣减后剩余库存低于 {@code mall.stock.alert-threshold} 时记录警告日志。</li>
 * </ul>
 */
@Component
public class StockService {

    private static final Logger log = LoggerFactory.getLogger(StockService.class);

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private SkuMapper skuMapper;

    // H-4 修复：无 SKU 商品的库存控制需要读取 product.stock 作懒加载兜底
    @Resource
    private ProductMapper productMapper;

    @Value("${mall.stock.lock-wait-seconds:3}")
    private long lockWaitSeconds;

    /**
     * @deprecated 审计修复（P1-3）后不再使用：tryLock 传 -1 由 Redisson Watchdog 自动续期，
     * 固定租期会让耗时超过租期的临界区失去互斥保护。保留字段仅为兼容既有配置与测试注入。
     */
    @Deprecated
    @Value("${mall.stock.lock-lease-seconds:10}")
    private long lockLeaseSeconds;

    @Value("${mall.stock.alert-threshold:10}")
    private int alertThreshold;

    /** Lua 脚本：原子性地懒加载库存 + 扣减 + 低库存预警 */
    private static final DefaultRedisScript<Long> DEDUCT_STOCK_SCRIPT = new DefaultRedisScript<>(
        "if tonumber(ARGV[1]) <= 0 then return -1 end; " +
        "local stock = redis.call('GET', KEYS[1]); " +
        "if stock == false then " +
        "  redis.call('SET', KEYS[1], ARGV[2]); " +
        "  stock = ARGV[2]; " +
        "end; " +
        "if tonumber(stock) < tonumber(ARGV[1]) then " +
        "  return -1; " +
        "end; " +
        "local newStock = tonumber(stock) - tonumber(ARGV[1]); " +
        "redis.call('SET', KEYS[1], newStock); " +
        "return newStock;",
        Long.class
    );

    /**
     * 审计修复（P0-2）：归还库存的 Lua 脚本——仅在 key 已存在时 INCRBY。
     * <p>原实现直接 {@code INCRBY}：当 key 不存在（预扣 key 未懒加载 / 已被
     * {@code evictStockRedisKey} 失效 / Redis 重启）时，key 会被初始化为 qty，
     * 等于把可售库存永久锁死为 qty（DB 实际库存远大于此），后续扣减全部报"库存不足"。</p>
     */
    private static final DefaultRedisScript<Long> RESTORE_IF_EXISTS_SCRIPT = new DefaultRedisScript<>(
        "if redis.call('EXISTS', KEYS[1]) == 1 then return redis.call('INCRBY', KEYS[1], ARGV[1]) else return 0 end",
        Long.class
    );

    private String stockKey(Long skuId) {
        return RedisKeyPrefix.STOCK + ":" + skuId;
    }

    private String lockKey(Long skuId) {
        return RedisKeyPrefix.STOCK_LOCK + ":" + skuId;
    }

    // H-4 修复：商品维度使用独立 key 命名空间（product 与 sku 的自增 id 空间重叠，禁止复用同一 key）
    private String productStockKey(Long productId) {
        return RedisKeyPrefix.STOCK + ":product:" + productId;
    }

    private String productLockKey(Long productId) {
        return RedisKeyPrefix.STOCK_LOCK + ":product:" + productId;
    }

    /**
     * 预扣减库存（使用 Redisson 分布式锁，自动续期）。
     *
     * @return true 扣减成功，false 库存不足
     */
    public boolean deduct(Long skuId, int quantity) {
        return deductWithLock(stockKey(skuId), lockKey(skuId), quantity,
                () -> {
                    Sku sku = skuMapper.selectById(skuId);
                    return sku != null && sku.getStock() != null ? sku.getStock() : 0;
                },
                "skuId=" + skuId);
    }

    /**
     * H-4 修复：无 SKU 商品的库存预扣减（基于 product.stock，与 SKU 同构的 Redis 方案）。
     *
     * @return true 扣减成功，false 库存不足
     */
    public boolean deductProduct(Long productId, int quantity) {
        return deductWithLock(productStockKey(productId), productLockKey(productId), quantity,
                () -> {
                    Product product = productMapper.selectById(productId);
                    return product != null && product.getStock() != null ? product.getStock() : 0;
                },
                "productId=" + productId);
    }

    /**
     * 归还预扣减的库存（使用 Redisson 分布式锁）。
     */
    public void rollback(Long skuId, int quantity) {
        rollbackWithLock(stockKey(skuId), lockKey(skuId), quantity);
    }

    /**
     * H-4 修复：归还无 SKU 商品预扣减的库存。
     */
    public void rollbackProduct(Long productId, int quantity) {
        rollbackWithLock(productStockKey(productId), productLockKey(productId), quantity);
    }

    /**
     * 通用扣减：分布式锁 + Lua 懒加载扣减（SKU 与商品维度共用）。
     */
    private boolean deductWithLock(String stockKey, String lockKey, int quantity,
                                   java.util.function.IntSupplier fallbackLoader, String logTag) {
        // 安全修复：扣减数量必须为正数。此前负数会绕过 Lua 的 stock < quantity 判断并把库存"减负"为增加，
        // 且失败归还时 rollbackWithLock 对 quantity<=0 直接 return，导致 Redis 库存被永久虚增
        if (quantity <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "商品数量必须大于0");
        }
        RLock lock = redissonClient.getLock(lockKey);

        try {
            // 审计修复（P1-3）：leaseTime 传 -1，Redisson 才会启用 Watchdog 自动续期。
            // 原实现传 lockLeaseSeconds=10：扣减逻辑（懒加载 DB 查询 + Lua）一旦超过 10s，
            // 锁会被自动释放，其他线程可并发进入临界区破坏预扣一致性，且 finally 中
            // isHeldByCurrentThread() 为 false 导致锁无法释放、续期也从未生效。
            if (!lock.tryLock(lockWaitSeconds, -1, TimeUnit.SECONDS)) {
                throw new BusinessException(ErrorCode.SYSTEM_BUSY);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.SYSTEM_BUSY);
        }

        try {
            // 懒加载 + 扣减：使用 Lua 脚本保证原子性（ARGV[1]=quantity, ARGV[2]=fallbackStock）
            int fallbackStock = 0;
            if (!stringRedisTemplate.hasKey(stockKey)) {
                fallbackStock = fallbackLoader.getAsInt();
            }
            Long remaining = stringRedisTemplate.execute(
                    DEDUCT_STOCK_SCRIPT,
                    Collections.singletonList(stockKey),
                    String.valueOf(quantity),
                    String.valueOf(fallbackStock)
            );
            if (remaining == null || remaining < 0) {
                return false;
            }
            // 低库存预警
            if (remaining <= alertThreshold) {
                log.warn("Low stock alert: {}, remaining={}, threshold={}", logTag, remaining, alertThreshold);
            }
            return true;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 通用归还：分布式锁 + Lua（仅在 key 已存在时 INCRBY，SKU 与商品维度共用）。
     */
    private void rollbackWithLock(String stockKey, String lockKey, int quantity) {
        if (quantity <= 0) return;
        RLock lock = redissonClient.getLock(lockKey);
        // 审计修复（P1-3）：原实现使用无参 lock.lock()，Redis 抖动或锁未释放时会无限阻塞
        // （调用方为退款/取消订单的 afterCommit 回调，阻塞即线程池耗尽）。
        // 现改为限时 tryLock + Watchdog 续期，获取失败立即报错，由上层事务/重试兜底。
        boolean acquired;
        try {
            acquired = lock.tryLock(lockWaitSeconds, -1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.SYSTEM_BUSY, "归还库存被中断，请稍后重试");
        }
        if (!acquired) {
            log.error("归还库存获取分布式锁失败，lockKey={}, stockKey={}, quantity={}",
                    lockKey, stockKey, quantity);
            throw new BusinessException(ErrorCode.SYSTEM_BUSY, "库存归还繁忙，请稍后重试");
        }
        try {
            // 审计修复（P0-2）：key 不存在时不初始化，避免可售库存被永久锁死为 qty
            stringRedisTemplate.execute(RESTORE_IF_EXISTS_SCRIPT,
                    Collections.singletonList(stockKey), String.valueOf(quantity));
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
