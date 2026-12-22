package com.pzhu.mall.modules.order.task;

import com.pzhu.mall.modules.order.mapper.OrderMapper;
import com.pzhu.mall.modules.order.service.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Issue #18：已发货订单超 7 天未手动确认收货时自动确认收货（状态 2 -> 4）。
 */
@Component
public class OrderAutoConfirmTask {

    private static final Logger log = LoggerFactory.getLogger(OrderAutoConfirmTask.class);
    private static final int BATCH_SIZE = 100;

    @Resource
    private OrderMapper orderMapper;

    @Resource
    private OrderService orderService;

    @Value("${mall.order.auto-confirm-days:7}")
    private int autoConfirmDays = 7;

    /** 每小时扫描一次。 */
    @Scheduled(cron = "0 0 * * * ?")
    public void autoConfirmShippedOrders() {
        LocalDateTime threshold = LocalDateTime.now().minusDays(autoConfirmDays);
        long lastId = 0L;
        List<Long> orderIds;
        try {
            orderIds = orderMapper.selectShippedForAutoConfirmAfterId(threshold, lastId, BATCH_SIZE);
        } catch (Exception e) {
            log.error("[自动确认收货] 扫描已发货订单失败", e);
            return;
        }
        if (orderIds == null || orderIds.isEmpty()) {
            return;
        }
        for (Long orderId : orderIds) {
            try {
                orderService.autoConfirmReceiveBySystem(orderId);
                log.info("[自动确认收货] 订单={} 超过 {} 天已自动确认收货", orderId, autoConfirmDays);
            } catch (Exception e) {
                log.warn("[自动确认收货] 订单={} 自动确认失败: {}", orderId, e.getMessage());
            }
        }
    }
}