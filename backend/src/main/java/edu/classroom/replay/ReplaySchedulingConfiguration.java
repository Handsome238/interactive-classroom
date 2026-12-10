package edu.classroom.replay;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 快照扫描使用独立调度线程，避免与 Outbox 发布、2 秒补偿巡检相互阻塞。
 * 关闭 app.replay.snapshot-enabled 时不注册调度器，测试可以直接调用生成服务。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ReplayProperties.class)
@EnableScheduling
@ConditionalOnProperty(prefix = "app.replay", name = "snapshot-enabled", havingValue = "true", matchIfMissing = true)
public class ReplaySchedulingConfiguration {
    @Bean(name = "replayTaskScheduler")
    ThreadPoolTaskScheduler replayTaskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("replay-snapshot-");
        return scheduler;
    }
}
