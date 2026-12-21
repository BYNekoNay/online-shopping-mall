package com.pzhu.mall.modules.order.component;

import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.modules.order.entity.StockCompensation;
import com.pzhu.mall.modules.order.mapper.OrderItemMapper;
import com.pzhu.mall.modules.order.mapper.StockCompensationMapper;
import com.pzhu.mall.modules.product.entity.Product;
import com.pzhu.mall.modules.product.entity.Sku;
import com.pzhu.mall.modules.product.mapper.ProductMapper;
import com.pzhu.mall.modules.product.mapper.SkuMapper;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/**
 * Redis 库存预扣减与归还服务。
 * <p>
 * 策略要点：
 * <ul>
 *   <li>库存 key（stock:{skuId}）永不过期，避免 Redis 重启后出现超卖。</li>
 *   <li>通过数据库原子 SQL（UPDATE ... WHERE stock >= ?）做最终一致性校验。</li>
 *   <li>F-01 修复：key 的语义是"可售 = DB 账面库存 − 未支付订单预留"（DB 库存支付时才
 *   实扣）。首次使用时懒加载值必须扣除存量未支付订单的预留量，否则商家改库存失效 key
 *   或 Redis 重启丢 key 后会把已预留库存再次售出（先下单的订单支付时报库存不足）。</li>
 *   <li>F-04 修复：归还失败落补偿记录由定时任务重试；另有对账方法按
 *   "DB 库存 − 未支付预留"重算现存 key，兜底未知漂移。</li>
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

    // F-01 修复：懒加载/对账时统计未支付订单预留（可选注入，单测未注入时预留按 0 处理）
    @Resource
    private OrderItemMapper orderItemMapper;

    // F-04 修复：归还失败补偿记录落库（可选注入，单测未注入时仅打日志）
    @Resource
    private StockCompensationMapper stockCompensationMapper;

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

    /**
     * F-01 修复：商家改库存的差值调整脚本——key 存在时 INCRBY 差值（负差值下限钳制为 0，
     * 商家把库存改到已预留量以下时可售量为 0，支付侧 DB CAS 兜底）；key 不存在时不动，
     * 下次扣减由懒加载按"DB 库存 − 未支付预留"重建。
     */
    private static final DefaultRedisScript<Long> ADJUST_IF_EXISTS_SCRIPT = new DefaultRedisScript<>(
        "if redis.call('EXISTS', KEYS[1]) == 1 then "
        + "local v = redis.call('INCRBY', KEYS[1], ARGV[1]); "
        + "if v < 0 then redis.call('SET', KEYS[1], 0); return 0 end; "
        + "return v else return -1 end",
        Long.class
    );

    /** F-04 修复：单次对账扫描的 key 上限，防止 key 量异常时任务长时间运行 */
    private static final int RECONCILE_SCAN_LIMIT = 2000;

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
                () -> sellableSkuStock(skuId),
                "skuId=" + skuId);
    }

    /**
     * H-4 修复：无 SKU 商品的库存预扣减（基于 product.stock，与 SKU 同构的 Redis 方案）。
     *
     * @return true 扣减成功，false 库存不足
     */
    public boolean deductProduct(Long productId, int quantity) {
        return deductWithLock(productStockKey(productId), productLockKey(productId), quantity,
                () -> sellableProductStock(productId),
                "productId=" + productId);
    }

    /**
     * F-01 修复：SKU 可售库存 = DB 账面库存 − 未支付订单预留（下限 0）。
     * <p>懒加载与对账共用此口径。当前正在创建的订单尚未落 order_item，不会被重复计入；
     * 已软删 SKU 查不到账面库存按 0 处理（新订单本就无法选中已删 SKU）。</p>
     */
    private int sellableSkuStock(Long skuId) {
        Sku sku = skuMapper.selectById(skuId);
        int dbStock = sku != null && sku.getStock() != null ? sku.getStock() : 0;
        int reserved = orderItemMapper != null ? orderItemMapper.sumUnpaidReservedBySku(skuId) : 0;
        return Math.max(0, dbStock - reserved);
    }

    /** F-01 修复：无 SKU 商品可售库存，口径同 {@link #sellableSkuStock}。 */
    private int sellableProductStock(Long productId) {
        Product product = productMapper.selectById(productId);
        int dbStock = product != null && product.getStock() != null ? product.getStock() : 0;
        int reserved = orderItemMapper != null ? orderItemMapper.sumUnpaidReservedByProduct(productId) : 0;
        return Math.max(0, dbStock - reserved);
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
     * F-04 修复：归还 SKU 预扣库存，失败时落补偿记录等待定时任务重试（不抛异常）。
     * <p>供事务提交后回调使用：DB 已提交、Redis 归还失败时，可售量会永久少算，
     * 补偿记录保证最终归还；对账任务再兜底未知漂移。</p>
     */
    public void rollbackWithCompensation(Long skuId, int quantity) {
        try {
            rollback(skuId, quantity);
        } catch (Exception e) {
            recordCompensation(StockCompensation.DIMENSION_SKU, skuId, quantity, e);
        }
    }

    /** F-04 修复：归还无 SKU 商品预扣库存，失败时落补偿记录（口径同上）。 */
    public void rollbackProductWithCompensation(Long productId, int quantity) {
        try {
            rollbackProduct(productId, quantity);
        } catch (Exception e) {
            recordCompensation(StockCompensation.DIMENSION_PRODUCT, productId, quantity, e);
        }
    }

    private void recordCompensation(int dimension, Long targetId, int quantity, Exception cause) {
        log.error("[库存] Redis 库存归还失败，落补偿记录待重试 dimension={} targetId={} qty={}",
                dimension, targetId, quantity, cause);
        if (stockCompensationMapper == null) {
            return;
        }
        try {
            StockCompensation record = new StockCompensation();
            record.setDimension(dimension);
            record.setTargetId(targetId);
            record.setQuantity(quantity);
            record.setRetryCount(0);
            record.setStatus(StockCompensation.STATUS_PENDING);
            record.setCreateTime(LocalDateTime.now());
            record.setUpdateTime(LocalDateTime.now());
            stockCompensationMapper.insert(record);
        } catch (Exception e) {
            // 补偿落库再失败只能靠对账任务按 DB 真值重算兜底
            log.error("[库存] 补偿记录落库失败 dimension={} targetId={} qty={}（依赖库存对账兜底）",
                    dimension, targetId, quantity, e);
        }
    }

    /**
     * F-01 修复：商家修改 SKU 库存后按差值调整 Redis 可售量（替代删 key）。
     * <p>差值 = 商家新库存 − 修改前账面库存。key 存在时 INCRBY 差值，预留量天然保留；
     * key 不存在时不动，下次扣减懒加载重建。调整失败抛异常，由调用方回退删 key
     * （懒加载已扣除预留，删 key 同样安全）。</p>
     */
    public void adjustSkuStock(Long skuId, int delta) {
        adjustWithLock(stockKey(skuId), lockKey(skuId), delta);
    }

    /** F-01 修复：商家修改无 SKU 商品库存后按差值调整 Redis 可售量（口径同上）。 */
    public void adjustProductStock(Long productId, int delta) {
        adjustWithLock(productStockKey(productId), productLockKey(productId), delta);
    }

    private void adjustWithLock(String stockKey, String lockKey, int delta) {
        if (delta == 0) {
            return;
        }
        RLock lock = acquireLock(lockKey);
        try {
            stringRedisTemplate.execute(ADJUST_IF_EXISTS_SCRIPT,
                    Collections.singletonList(stockKey), String.valueOf(delta));
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * F-04 修复：对账单个 SKU 的 Redis 可售量——按"DB 账面库存 − 未支付预留"重算，
     * 与现存 key 不一致时在锁内修正。SKU 已不存在（软删/硬删）时删除残留 key。
     *
     * @return true 发生了修正（含删除残留 key）
     */
    public boolean reconcileSku(Long skuId) {
        Sku sku = skuMapper.selectById(skuId);
        if (sku == null) {
            return deleteStaleKey(stockKey(skuId), lockKey(skuId));
        }
        return reconcileWithLock(stockKey(skuId), lockKey(skuId), sellableSkuStock(skuId), "skuId=" + skuId);
    }

    /** F-04 修复：对账单个无 SKU 商品的 Redis 可售量（口径同 {@link #reconcileSku}）。 */
    public boolean reconcileProduct(Long productId) {
        Product product = productMapper.selectById(productId);
        if (product == null) {
            return deleteStaleKey(productStockKey(productId), productLockKey(productId));
        }
        return reconcileWithLock(productStockKey(productId), productLockKey(productId),
                sellableProductStock(productId), "productId=" + productId);
    }

    /**
     * F-04 修复：对账全部现存库存 key（供定时任务调用）。
     * <p>只修正已存在的 key，缺失的 key 由懒加载按正确口径重建。扣减与订单落库之间
     * 存在毫秒级在途窗口，对账可能瞬时高估可售量；支付侧 DB 原子扣减是最终防线，
     * 不会实际超卖。单 key 对账失败只记日志，不中断整批。</p>
     *
     * @return 本次修正的 key 数
     */
    public int reconcileAllExistingKeys() {
        int adjusted = 0;
        int scanned = 0;
        ScanOptions options = ScanOptions.scanOptions()
                .match(RedisKeyPrefix.STOCK + ":*")
                .count(100)
                .build();
        try (Cursor<String> cursor = stringRedisTemplate.scan(options)) {
            while (cursor.hasNext() && scanned < RECONCILE_SCAN_LIMIT) {
                String key = cursor.next();
                scanned++;
                try {
                    if (reconcileKey(key)) {
                        adjusted++;
                    }
                } catch (Exception e) {
                    log.warn("[库存对账] 单 key 对账失败 key={}（下轮重试）", key, e);
                }
            }
        } catch (Exception e) {
            log.error("[库存对账] 扫描库存 key 失败（下轮重试）", e);
        }
        if (adjusted > 0) {
            log.warn("[库存对账] 本轮扫描 {} 个 key，修正 {} 个漂移 key", scanned, adjusted);
        }
        return adjusted;
    }

    private boolean reconcileKey(String key) {
        String suffix = key.substring(RedisKeyPrefix.STOCK.length() + 1);
        if (suffix.startsWith("product:")) {
            return reconcileProduct(Long.valueOf(suffix.substring("product:".length())));
        }
        return reconcileSku(Long.valueOf(suffix));
    }

    private boolean reconcileWithLock(String stockKey, String lockKey, int expected, String logTag) {
        RLock lock = acquireLock(lockKey);
        try {
            String current = stringRedisTemplate.opsForValue().get(stockKey);
            if (current == null) {
                // key 不存在：懒加载会按正确口径重建，对账不主动创建
                return false;
            }
            int currentValue;
            try {
                currentValue = Integer.parseInt(current.trim());
            } catch (NumberFormatException e) {
                log.warn("[库存对账] key 值不可解析，按 DB 真值重写 {} key={} value={}", logTag, stockKey, current);
                stringRedisTemplate.opsForValue().set(stockKey, String.valueOf(expected));
                return true;
            }
            if (currentValue == expected) {
                return false;
            }
            log.warn("[库存对账] 可售量漂移修正 {} key={} redis={} expected={}", logTag, stockKey, currentValue, expected);
            stringRedisTemplate.opsForValue().set(stockKey, String.valueOf(expected));
            return true;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private boolean deleteStaleKey(String stockKey, String lockKey) {
        RLock lock = acquireLock(lockKey);
        try {
            Boolean deleted = stringRedisTemplate.delete(stockKey);
            return Boolean.TRUE.equals(deleted);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private RLock acquireLock(String lockKey) {
        RLock lock = redissonClient.getLock(lockKey);
        boolean acquired;
        try {
            acquired = lock.tryLock(lockWaitSeconds, -1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.SYSTEM_BUSY, "库存操作被中断，请稍后重试");
        }
        if (!acquired) {
            throw new BusinessException(ErrorCode.SYSTEM_BUSY, "库存操作繁忙，请稍后重试");
        }
        return lock;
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
