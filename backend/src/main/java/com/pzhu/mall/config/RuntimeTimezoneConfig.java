package com.pzhu.mall.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import javax.annotation.PostConstruct;
import java.util.TimeZone;

/**
 * 运行期时区与定时任务线程池统一配置。
 *
 * <p>#15：容器/服务器可能使用 UTC，而 JDBC 会话与数据库默认值使用 Asia/Shanghai；
 * 这里在应用启动最早期统一 JVM 默认时区，使 {@code LocalDateTime.now()}、cron、统计“今日”
 * 与 DB 墙钟一致；同时为 {@code @Scheduled} 配置多线程调度，避免推荐全量刷新阻塞
 * 订单超时、库存对账等分钟级任务。</p>
 */
@Configuration
public class RuntimeTimezoneConfig {

    public static final String APP_TIME_ZONE = "Asia/Shanghai";

    @PostConstruct
    public void initDefaultTimeZone() {
        TimeZone.setDefault(TimeZone.getTimeZone(APP_TIME_ZONE));
    }

    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(6);
        scheduler.setThreadNamePrefix("mall-sched-");
        // CronTrigger 未显式指定时区时使用 JVM 默认时区，已由 initDefaultTimeZone 固定为 Asia/Shanghai
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        scheduler.initialize();
        return scheduler;
    }
}