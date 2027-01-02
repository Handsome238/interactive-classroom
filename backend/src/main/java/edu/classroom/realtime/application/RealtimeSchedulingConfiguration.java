package edu.classroom.realtime.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RealtimeProperties.class)
public class RealtimeSchedulingConfiguration {
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnExpression("${app.realtime.outbox-enabled:true} or ${app.realtime.reconciler-enabled:true} or ${app.realtime.heartbeat-check-enabled:true}")
    static class Scheduling {
        @Bean
        ThreadPoolTaskScheduler realtimeTaskScheduler() {
            var scheduler = new ThreadPoolTaskScheduler();
            // Broker confirm 等待不能阻塞活跃课堂的补偿任务。
            scheduler.setPoolSize(2);
            scheduler.setThreadNamePrefix("realtime-");
            return scheduler;
        }
    }
}
