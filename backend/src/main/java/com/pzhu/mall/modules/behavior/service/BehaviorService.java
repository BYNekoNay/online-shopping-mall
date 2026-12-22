package com.pzhu.mall.modules.behavior.service;

import com.pzhu.mall.common.exception.BusinessException;
import com.pzhu.mall.common.enums.ErrorCode;
import com.pzhu.mall.common.config.RedisKeyPrefix;
import com.pzhu.mall.modules.behavior.dto.PageViewDTO;
import com.pzhu.mall.modules.behavior.dto.PageLeaveDTO;
import com.pzhu.mall.modules.behavior.dto.RecommendClickDTO;
import com.pzhu.mall.modules.behavior.dto.RecommendExposureDTO;
import com.pzhu.mall.modules.behavior.entity.UserBehavior;
import com.pzhu.mall.modules.behavior.mapper.UserBehaviorMapper;
import com.pzhu.mall.modules.behavior.entity.PageViewLog;
import com.pzhu.mall.modules.behavior.mapper.PageViewLogMapper;
import com.pzhu.mall.security.LoginUserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 用户行为服务。
 */
@Service
public class BehaviorService {

    private static final Logger log = LoggerFactory.getLogger(BehaviorService.class);

    @Resource
    private UserBehaviorMapper userBehaviorMapper;

    @Resource
    private PageViewLogMapper pageViewLogMapper;

    @Resource
    private com.pzhu.mall.modules.behavior.mapper.RecommendExposureLogMapper recommendExposureLogMapper;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private com.pzhu.mall.modules.recommend.service.RecommendCalculateService recommendCalculateService;

    /** 推荐缓存清理统一入口（RecommendCalculateService 不再自行实现，避免循环依赖） */
    @Resource
    private com.pzhu.mall.modules.recommend.service.RecommendService recommendService;

    /** 第10批 P1：离线刷新分布式互斥客户端（单测/未配置时可为 null，降级为 JVM 锁） */
    @Resource
    private org.redisson.api.RedissonClient redissonClient;

    /**
     * 第10批 P1：推荐准实时刷新独立有界线程池。
     * 原实现使用 ForkJoinPool.commonPool()（公共池无界排队且与业务计算抢占），行为洪峰可能拖垮全局。
     */
    private static final java.util.concurrent.ThreadPoolExecutor RECOMMEND_REFRESH_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    2, 4, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(200),
                    r -> {
                        Thread t = new Thread(r, "recommend-realtime-refresh");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /** 安全修复：单用户行为上报频率上限（10 分钟 300 条），防止脚本刷行为污染推荐矩阵 */
    private static final int BEHAVIOR_MAX_PER_WINDOW = 300;
    private static final Duration BEHAVIOR_WINDOW = Duration.ofMinutes(10);

    /** 审计修复（P1-16）：曝光埋点单次上报商品数上限 */
    private static final int MAX_EXPOSURE_PRODUCTS = 50;

    /** 审计修复（P1-16）：推荐位 source 长度上限（recommend_exposure_log.source 列宽） */
    private static final int MAX_SOURCE_LENGTH = 32;

    /**
     * 审计修复（P1-16）：频率限制 Lua 脚本——首次计数时原子设置过期时间，
     * 避免 INCR 与 EXPIRE 之间崩溃导致计数键永不过期。
     */
    private static final org.springframework.data.redis.core.script.DefaultRedisScript<Long> RATE_LIMIT_SCRIPT =
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                    "local c = redis.call('INCR', KEYS[1])\n"
                            + "if c == 1 then redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1])) end\n"
                            + "return c",
                    Long.class);

    /**
     * 记录用户行为（浏览/收藏/购买/评价）。
     *
     * @param userId       用户ID，未登录传 null
     * @param productId    商品ID
     * @param behaviorType 1=浏览, 2=收藏, 3=购买, 4=评价, 5=加购
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean record(Long userId, Long productId, Integer behaviorType) {
        // 安全修复：频率限制（Redis 不可用时降级放行，不影响主流程）
        // 第6批 P1-11：返回 boolean 供调用方（如推荐点击埋点）识别限流丢弃，避免限流后仍写曝光日志
        if (userId != null && isBehaviorRateExceeded(userId)) {
            log.warn("[行为] 用户={} 上报过于频繁，本次行为已丢弃", userId);
            return false;
        }
        // F-03 修复：收藏（type=2）去重——同用户同商品已收藏则跳过，避免收藏列表重复
        if (behaviorType != null && behaviorType == 2 && userId != null && productId != null) {
            Long existing = userBehaviorMapper.selectCount(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<UserBehavior>()
                            .eq(UserBehavior::getUserId, userId)
                            .eq(UserBehavior::getProductId, productId)
                            .eq(UserBehavior::getBehaviorType, 2)
            );
            if (existing != null && existing > 0) {
                log.debug("[行为] 用户={} 已收藏商品={}，跳过重复收藏", userId, productId);
                return false;
            }
        }
        UserBehavior ub = new UserBehavior();
        ub.setUserId(userId);
        ub.setProductId(productId);
        // NP_NULL_ON_SOME_PATH 修复：behaviorType 为 null 时 switch 会 NPE，统一按浏览(1)兜底
        if (behaviorType == null) {
            behaviorType = 1;
        }
        ub.setBehaviorType(behaviorType);
        // M-10 修复：存储权重与推荐算法 RecommendCalculateService.getWeight() 口径对齐
        // （浏览=1.0 / 收藏=3.0 / 购买=5.0 / 评价=4.0），避免 DB 存储值与算法实际权重不一致
        BigDecimal weight = switch (behaviorType) {
            case 2 -> new BigDecimal("3.00");  // 收藏
            case 3 -> new BigDecimal("5.00");  // 购买
            case 4 -> new BigDecimal("4.00");  // 评价
            default -> new BigDecimal("1.00"); // 浏览
        };
        ub.setBehaviorWeight(weight);
        try {
            userBehaviorMapper.insert(ub);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // F-18 修复：收藏唯一键（uk_user_favorite，V7）兜底"先查后插"的并发窗口——
            // 两请求同时通过上方 count 检查时后插入者撞键，按已收藏处理而非报错；
            // 非收藏行为不参与唯一约束，撞键属异常情况，照常抛出。
            if (behaviorType == 2) {
                log.debug("[行为] 用户={} 已收藏商品={}（唯一约束兜底），跳过重复收藏", userId, productId);
                return false;
            }
            throw e;
        }

        // L2-01 修复：购买行为后准实时刷新该用户推荐（创新点④"准实时"接线）。
        // 异步执行 + Redis 节流（同用户 10 分钟内最多触发一次），避免高频重算；
        // 失败不影响主流程（best-effort），行为已落库，定时任务仍会兜底。
        // SB-01 修复：behaviorType 已在上方 null 兜底（=1），此处去掉冗余空检
        if (behaviorType == 3 && userId != null) {
            triggerAsyncRecommendRefresh(userId);
        }
        return true;
    }

    private boolean isBehaviorRateExceeded(Long userId) {
        if (stringRedisTemplate == null) {
            return false;
        }
        try {
            String key = RedisKeyPrefix.BEHAVIOR + ":rate:" + userId;
            // 审计修复（P1-16）：改为 Lua 原子 INCR + EXPIRE。
            // 原实现 INCR 后再单独 EXPIRE，两步之间若进程崩溃/重启，计数键永不过期，
            // 用户行为上报会被永久限流（表现为"浏览/收藏突然不记录"）。
            Long count = stringRedisTemplate.execute(RATE_LIMIT_SCRIPT,
                    java.util.Collections.singletonList(key),
                    String.valueOf(BEHAVIOR_WINDOW.getSeconds()));
            if (count == null) {
                return false;
            }
            return count > BEHAVIOR_MAX_PER_WINDOW;
        } catch (org.springframework.dao.DataAccessException e) {
            // Redis 不可用时降级放行，保证正常业务不受影响
            log.debug("[行为埋点] 限流脚本执行失败，降级放行 userId={}", userId, e);
            return false;
        }
    }

    /**
     * L2-01 修复：异步触发单用户推荐刷新（Redis 节流：同用户 10 分钟窗口）。
     * <p>审计修复（P0-5）：若当前存在活跃事务（如下单流程），异步刷新延迟到事务提交后触发，
     * 否则异步线程读不到刚写入的购买记录，推荐结果基于旧数据。</p>
     */
    private void triggerAsyncRecommendRefresh(Long userId) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            doTriggerAsyncRecommendRefresh(userId);
                        }
                    });
            return;
        }
        doTriggerAsyncRecommendRefresh(userId);
    }

    private void doTriggerAsyncRecommendRefresh(Long userId) {
        try {
            // 节流：SET NX + TTL 10 分钟，成功才提交异步任务
            String throttleKey = RedisKeyPrefix.RECOMMEND + ":refresh:" + userId;
            Boolean acquired = stringRedisTemplate.opsForValue()
                    .setIfAbsent(throttleKey, "1", Duration.ofMinutes(10));
            if (Boolean.TRUE.equals(acquired)) {
                try {
                    RECOMMEND_REFRESH_EXECUTOR.execute(() -> {
                        // 第10批 P1：与离线全量/增量刷新互斥（先尝试同一把 Redisson 分布式锁，再取 JVM 锁）
                        org.redisson.api.RLock distributedLock = null;
                        boolean distributedAcquired = true;
                        if (redissonClient != null) {
                            try {
                                distributedLock = redissonClient.getLock(
                                        com.pzhu.mall.modules.recommend.task.RecommendRefreshTask.TASK_LOCK_KEY);
                                distributedAcquired = distributedLock.tryLock(0, -1, java.util.concurrent.TimeUnit.SECONDS);
                            } catch (Exception lockEx) {
                                log.warn("[推荐-准实时] 获取分布式锁异常，降级仅使用本机锁", lockEx);
                            }
                        }
                        if (!distributedAcquired) {
                            log.info("[推荐-准实时] 离线刷新任务正在执行，用户={} 本次刷新跳过", userId);
                            try {
                                stringRedisTemplate.delete(throttleKey);
                            } catch (Exception deleteEx) {
                                // 失败等待 TTL 自动释放，仅记日志便于排查 Redis 抖动
                                log.debug("[推荐-准实时] 释放节流键失败（等待 TTL 过期）userId={}", userId, deleteEx);
                            }
                            return;
                        }
                        com.pzhu.mall.modules.recommend.service.RecommendCalculateService.REFRESH_LOCK.lock();
                        try {
                            recommendCalculateService.calculateForUser(userId);
                            // 重算后清理该用户推荐 ZSet 缓存，使新结果立即生效（否则最多 24h 后才可见）
                            recommendService.evictUserRecommendCache(userId);
                        } catch (Exception e) {
                            log.warn("[推荐-准实时] 用户={} 异步刷新失败（定时任务兜底）", userId, e);
                        } finally {
                            com.pzhu.mall.modules.recommend.service.RecommendCalculateService.REFRESH_LOCK.unlock();
                            if (distributedLock != null) {
                                try {
                                    if (distributedLock.isHeldByCurrentThread()) {
                                        distributedLock.unlock();
                                    }
                                } catch (Exception unlockEx) {
                                    // watchdog 到期自动释放，仅记日志
                                    log.debug("[推荐-准实时] 释放分布式锁失败（watchdog 自动释放）userId={}", userId, unlockEx);
                                }
                            }
                        }
                    });
                    log.info("[推荐-准实时] 用户={} 已提交异步推荐刷新", userId);
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    // 有界队列已满：释放节流键，允许后续行为再次尝试
                    try {
                        stringRedisTemplate.delete(throttleKey);
                    } catch (Exception deleteEx) {
                        log.debug("[推荐-准实时] 队列满后释放节流键失败（等待 TTL 过期）userId={}", userId, deleteEx);
                    }
                    log.warn("[推荐-准实时] 用户={} 刷新队列已满，本次丢弃（定时任务兜底）", userId);
                }
            } else {
                log.debug("[推荐-准实时] 用户={} 10分钟内已刷新过，跳过", userId);
            }
        } catch (Exception e) {
            // Redis 不可用等场景降级：本次不刷新，靠定时任务兜底
            log.warn("[推荐-准实时] 用户={} 提交刷新失败，降级跳过", userId, e);
        }
    }

    /**
     * 记录推荐位曝光（落库 recommend_exposure_log，clicked=0；不入 user_behavior，避免污染算法评分矩阵）。
     * <p>BE-02 修复：原实现仅打日志不落库，导致 CTR 统计（任务书 7.6）依赖预生成推荐数近似。
     * 现逐商品落库一条曝光记录，点击时回标 clicked=1，CTR = 点击数/曝光数。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void recordRecommendExposure(RecommendExposureDTO dto) {
        Long userId = dto.getUserId();
        String source = dto.getSource() != null ? dto.getSource() : "home-guess";
        List<Long> productIds = dto.getProductIds();
        log.info("[推荐-曝光] 用户={} 来源={} 商品数={}",
                userId, source, productIds != null ? productIds.size() : 0);
        // #25 N-09：整批曝光请求幂等（同一用户同一 requestId 短窗口内只落库一次）
        String exposureRequestId = dto.getRequestId();
        if (exposureRequestId != null && !exposureRequestId.isBlank() && stringRedisTemplate != null) {
            String rid = exposureRequestId.trim();
            if (rid.length() > 64) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "requestId 最长64字符");
            }
            try {
                String dedupeKey = RedisKeyPrefix.RECOMMEND + ":exposure:req:"
                        + (userId == null ? "anon" : userId) + ":" + rid;
                Boolean first = stringRedisTemplate.opsForValue()
                        .setIfAbsent(dedupeKey, "1", Duration.ofMinutes(10));
                if (Boolean.FALSE.equals(first)) {
                    log.info("[推荐-曝光] 重复请求已忽略 用户={} requestId={}", userId, rid);
                    return;
                }
            } catch (Exception e) {
                log.warn("[推荐-曝光] 幂等键写入失败，降级放行 用户={} requestId={}", userId, rid, e);
            }
        }
        if (productIds == null || productIds.isEmpty()) {
            return;
        }
        // 审计修复（P1-16）：曝光埋点同样纳入频率限制（此前仅 record() 限流，曝光可被脚本无限刷库）
        if (userId != null && isBehaviorRateExceeded(userId)) {
            log.warn("[推荐-曝光] 用户={} 上报过于频繁，本次曝光已丢弃", userId);
            return;
        }
        // 审计修复（P1-16）：单次上报商品数与 source 长度校验，防止超大报文刷库 / 超长字符串写库报错
        if (productIds.size() > MAX_EXPOSURE_PRODUCTS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "单次曝光商品数不能超过 " + MAX_EXPOSURE_PRODUCTS);
        }
        if (source.length() > MAX_SOURCE_LENGTH) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "推荐位来源 source 最长 " + MAX_SOURCE_LENGTH + " 字符");
        }
        LocalDateTime now = LocalDateTime.now();
        for (Long productId : productIds) {
            if (productId == null) {
                continue;
            }
            com.pzhu.mall.modules.behavior.entity.RecommendExposureLog record =
                    new com.pzhu.mall.modules.behavior.entity.RecommendExposureLog();
            record.setUserId(userId);
            record.setSource(source);
            record.setProductId(productId);
            record.setClicked(0);
            record.setCreateTime(now);
            try {
                recommendExposureLogMapper.insert(record);
            } catch (Exception e) {
                // 曝光埋点为 best-effort，失败不影响主流程
                log.warn("[推荐-曝光] 落库失败 productId={}", productId, e);
            }
        }
    }

    /**
     * 记录推荐位点击（记为浏览行为 type=1 入 user_behavior；并将对应曝光标记 clicked=1）。
     * <p>BE-02 修复：点击回标最近一条未点击的曝光记录（同用户+同商品+同来源），
     * 无曝光记录则插入一条 clicked=1（点击未曝光过的商品按已点击计），保证 CTR 分母=曝光数、分子=点击数。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void recordRecommendClick(RecommendClickDTO dto) {
        log.info("[推荐-点击] 用户={} 来源={} 商品={} 位置={}",
                dto.getUserId(), dto.getSource(), dto.getProductId(), dto.getPosition());
        // 第6批 P1-11：source 长度校验（与曝光同一列宽上限）
        String source = dto.getSource() != null ? dto.getSource() : "home-guess";
        if (source.length() > MAX_SOURCE_LENGTH) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "推荐位来源 source 最长 " + MAX_SOURCE_LENGTH + " 字符");
        }
        // 点击记为浏览行为（type=1），纳入评分矩阵；
        // 若被行为限流/去重丢弃，直接返回，不再回标或写曝光日志（避免绕过限流刷曝光）
        boolean recorded = record(dto.getUserId(), dto.getProductId(), 1);
        if (!recorded) {
            log.info("[推荐-点击] 行为被限流或去重丢弃，跳过曝光回标 用户={} 商品={}",
                    dto.getUserId(), dto.getProductId());
            return;
        }

        // 回标曝光：同用户+同商品+同来源 最新一条 → clicked=1
        // 审计修复（P1-16）：原实现用 `UPDATE ... WHERE clicked=0 LIMIT 1`（无 ORDER BY），
        // MySQL 更新的是任意一条而非最新一条，CTR 分子会回标到最早的曝光上。
        // 改为先按 create_time DESC 取最新一条的目标 id，再按主键原子更新。
        Long userId = dto.getUserId();
        Long productId = dto.getProductId();
        if (userId != null && productId != null) {
            com.pzhu.mall.modules.behavior.entity.RecommendExposureLog latest =
                    recommendExposureLogMapper.selectOne(
                            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<
                                    com.pzhu.mall.modules.behavior.entity.RecommendExposureLog>()
                                    .eq(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getUserId, userId)
                                    .eq(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getProductId, productId)
                                    .eq(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getSource, source)
                                    .orderByDesc(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getCreateTime)
                                    .last("LIMIT 1")
                    );
            int updated = 0;
            if (latest != null && latest.getId() != null) {
                updated = recommendExposureLogMapper.update(null,
                        new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<
                                com.pzhu.mall.modules.behavior.entity.RecommendExposureLog>()
                                .set(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getClicked, 1)
                                .eq(com.pzhu.mall.modules.behavior.entity.RecommendExposureLog::getId, latest.getId())
                );
            }
            if (updated == 0) {
                // 无曝光记录：插入一条 clicked=1（视为已点击）
                com.pzhu.mall.modules.behavior.entity.RecommendExposureLog record =
                        new com.pzhu.mall.modules.behavior.entity.RecommendExposureLog();
                record.setUserId(userId);
                record.setSource(source);
                record.setProductId(productId);
                record.setClicked(1);
                record.setCreateTime(LocalDateTime.now());
                try {
                    recommendExposureLogMapper.insert(record);
                } catch (Exception e) {
                    log.warn("[推荐-点击] 曝光日志插入失败 productId={}", productId, e);
                }
            }
        }
    }

    /**
     * 记录页面进入。
     */
    private static final int PAGE_VIEW_MAX_PER_WINDOW = 120;

    public Long recordPageEnter(PageViewDTO dto) {
        // 安全修复：匿名不落库（此前匿名请求可无限写入 page_view_log 刷库），直接返回 null
        Long currentUserId = LoginUserContext.getCurrentUserId();
        if (currentUserId == null) {
            return null;
        }
        // 第8批 P1：页面进入埋点接入频率限制，防止脚本刷爆 page_view_log
        if (isPageViewRateExceeded(currentUserId)) {
            log.warn("[行为] 用户={} 页面进入埋点过于频繁，本次丢弃", currentUserId);
            return null;
        }
        PageViewLog log = new PageViewLog();
        // M-26 修复：userId 只取登录态，不信任前端传入值，防止伪造他人页面访问日志（与 M-11 口径一致）
        log.setUserId(currentUserId);
        log.setSessionId(dto.getSessionId());
        log.setPagePath(dto.getPagePath());
        log.setReferrerPage(dto.getReferrerPage());
        log.setEnterTime(LocalDateTime.now());
        pageViewLogMapper.insert(log);
        return log.getId();
    }

    /**
     * 回填页面离开信息。
     */
    private boolean isPageViewRateExceeded(Long userId) {
        if (stringRedisTemplate == null) {
            return false;
        }
        try {
            String key = RedisKeyPrefix.BEHAVIOR + ":rate:page:" + userId;
            Long count = stringRedisTemplate.execute(RATE_LIMIT_SCRIPT,
                    java.util.Collections.singletonList(key),
                    String.valueOf(BEHAVIOR_WINDOW.getSeconds()));
            return count != null && count > PAGE_VIEW_MAX_PER_WINDOW;
        } catch (org.springframework.dao.DataAccessException e) {
            log.debug("[行为埋点] 页面浏览限流脚本执行失败，降级放行 userId={}", userId, e);
            return false;
        }
    }

    /**
     * 回填页面离开信息。
     */
    public void recordPageLeave(Long id, Integer stayDuration) {
        Long currentUserId = LoginUserContext.getCurrentUserId();
        // 第8批 P1：leave 必须登录且只能更新本人记录，禁止匿名改写 user_id IS NULL 的历史数据
        if (currentUserId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        PageViewLog log = pageViewLogMapper.selectById(id);
        if (log == null) {
            return;
        }
        // M-27 修复：校验日志归属，防止越权回填他人页面停留数据
        if (!currentUserId.equals(log.getUserId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        // M-27 修复：停留时长封顶（负数归零，上限 24h=86400 秒），防止脏数据/整型溢出
        int capped = stayDuration == null ? 0 : Math.min(Math.max(stayDuration, 0), 86400);
        log.setLeaveTime(LocalDateTime.now());
        log.setStayDuration(capped);
        // #25 N-10：原子条件更新 leave_time IS NULL，重复回填/并发回填只生效一次
        int updated = pageViewLogMapper.update(null,
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<PageViewLog>()
                        .set("leave_time", log.getLeaveTime())
                        .set("stay_duration", capped)
                        .eq("id", id)
                        .isNull("leave_time"));
        if (updated == 0) {
            // 重复回填（leave_time 已非空）幂等忽略
        }
    }
}
