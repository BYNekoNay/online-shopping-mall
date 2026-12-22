package com.pzhu.mall.modules.order.task;

import com.pzhu.mall.modules.order.entity.Refund;
import com.pzhu.mall.modules.order.mapper.RefundMapper;
import com.pzhu.mall.modules.order.service.RefundService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Issue #18：退款待审核超时自动拒绝任务。
 * <p>商家超过 72h 未审核时自动拒绝，还原 prev_order_status 并释放幂等键，避免订单永久卡在退款中(6)。</p>
 */
@Component
public class RefundTimeoutTask {

    private static final Logger log = LoggerFactory.getLogger(RefundTimeoutTask.class);
    private static final int BATCH_SIZE = 100;

    @Resource
    private RefundMapper refundMapper;

    @Resource
    private RefundService refundService;

    @Resource
    private com.pzhu.mall.modules.order.mapper.OrderMapper orderMapper;

    @Value("${mall.refund.auto-reject-hours:72}")
    private int autoRejectHours = 72;

    /** 每 10 分钟扫描一次超时待审核退款。 */
    @Scheduled(cron = "0 */10 * * * ?")
    public void autoRejectTimeoutRefunds() {
        LocalDateTime threshold = LocalDateTime.now().minusHours(autoRejectHours);
        List<Refund> timeoutList;
        try {
            timeoutList = refundMapper.selectList(new LambdaQueryWrapper<Refund>()
                    .eq(Refund::getStatus, 0)
                    .le(Refund::getCreateTime, threshold)
                    .orderByAsc(Refund::getId)
                    .last("LIMIT " + BATCH_SIZE));
        } catch (Exception e) {
            log.error("[退款超时] 扫描待审核退款失败", e);
            return;
        }
        if (timeoutList == null || timeoutList.isEmpty()) {
            return;
        }
        for (Refund refund : timeoutList) {
            try {
                com.pzhu.mall.modules.order.entity.Order order = orderMapper.selectById(refund.getOrderId());
                if (order == null) {
                    log.warn("[退款超时] 退款关联订单不存在 refundId={} orderId={}", refund.getId(), refund.getOrderId());
                    continue;
                }
                refundService.audit(refund.getId(), false, "商家超时未处理，系统自动拒绝", order.getShopId());
                log.info("[退款超时] 已自动拒绝 refundId={} orderId={}", refund.getId(), refund.getOrderId());
            } catch (Exception e) {
                // 并发审核/已被处理：单条失败不影响其他退款
                log.warn("[退款超时] 自动拒绝失败（可能已被商家处理）refundId={}: {}", refund.getId(), e.getMessage());
            }
        }
    }
}