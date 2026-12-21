package com.pzhu.mall.modules.order.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.pzhu.mall.modules.order.component.StockService;
import com.pzhu.mall.modules.order.entity.StockCompensation;
import com.pzhu.mall.modules.order.mapper.StockCompensationMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Redis 库存补偿重试与对账定时任务（F-01/F-04 修复）。
 * <p>
 * 每分钟执行两步：
 * <ol>
 *   <li>重试 {@code stock_compensation} 中待处理的归还补偿（取消/退款提交后
 *   Redis 归还失败的精确数量），成功置已完成，重试超限置已放弃并告警；</li>
 *   <li>对账全部现存库存 key：按"DB 账面库存 − 未支付订单预留"重算可售量，
 *   兜底进程崩溃等未知原因造成的漂移。</li>
 * </ol>
 */
@Component
public class StockReconcileTask {

    private static final Logger log = LoggerFactory.getLogger(StockReconcileTask.class);

    /** 单条补偿最大重试次数，超限置已放弃（仍有对账按 DB 真值兜底） */
    static final int MAX_RETRY_COUNT = 10;

    /** 单批处理的补偿记录上限 */
    static final int BATCH_SIZE = 100;

    @Resource
    private StockCompensationMapper stockCompensationMapper;

    @Resource
    private StockService stockService;

    @Scheduled(cron = "0 * * * * ?")
    public void reconcileStock() {
        retryCompensations();
        stockService.reconcileAllExistingKeys();
    }

    void retryCompensations() {
        List<StockCompensation> pending = stockCompensationMapper.selectList(
                new LambdaQueryWrapper<StockCompensation>()
                        .eq(StockCompensation::getStatus, StockCompensation.STATUS_PENDING)
                        .orderByAsc(StockCompensation::getId)
                        .last("LIMIT " + BATCH_SIZE));
        if (pending == null || pending.isEmpty()) {
            return;
        }
        for (StockCompensation record : pending) {
            retryOne(record);
        }
    }

    private void retryOne(StockCompensation record) {
        try {
            if (Integer.valueOf(StockCompensation.DIMENSION_SKU).equals(record.getDimension())) {
                stockService.rollback(record.getTargetId(), record.getQuantity());
            } else {
                stockService.rollbackProduct(record.getTargetId(), record.getQuantity());
            }
            updateRecord(record.getId(), StockCompensation.STATUS_DONE,
                    record.getRetryCount() != null ? record.getRetryCount() : 0);
            log.info("[库存补偿] 归还重试成功 id={} dimension={} targetId={} qty={}",
                    record.getId(), record.getDimension(), record.getTargetId(), record.getQuantity());
        } catch (Exception e) {
            int retries = (record.getRetryCount() != null ? record.getRetryCount() : 0) + 1;
            if (retries >= MAX_RETRY_COUNT) {
                updateRecord(record.getId(), StockCompensation.STATUS_ABANDONED, retries);
                log.error("[库存补偿] 归还重试超限放弃 id={} dimension={} targetId={} qty={} retries={}"
                                + "（库存对账将按 DB 真值兜底）",
                        record.getId(), record.getDimension(), record.getTargetId(), record.getQuantity(), retries, e);
            } else {
                updateRecord(record.getId(), StockCompensation.STATUS_PENDING, retries);
                log.warn("[库存补偿] 归还重试失败 id={} dimension={} targetId={} qty={} retries={}（下轮继续）",
                        record.getId(), record.getDimension(), record.getTargetId(), record.getQuantity(), retries, e);
            }
        }
    }

    private void updateRecord(Long id, int status, int retryCount) {
        stockCompensationMapper.update(null,
                new LambdaUpdateWrapper<StockCompensation>()
                        .set(StockCompensation::getStatus, status)
                        .set(StockCompensation::getRetryCount, retryCount)
                        .set(StockCompensation::getUpdateTime, LocalDateTime.now())
                        .eq(StockCompensation::getId, id));
    }
}
