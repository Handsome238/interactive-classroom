package edu.classroom.realtime.application;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
public class RealtimeRuntimeConfiguration {
    @Bean
    Clock realtimeClock() { return Clock.systemUTC(); }

    @Bean
    ThreadPoolTaskExecutor gatewayExecutor() {
        return pool("gateway-", 8, 512);
    }

    @Bean
    ThreadPoolTaskExecutor teacherDeliveryExecutor() {
        return pool("teacher-delivery-", 2, 256);
    }

    @Bean
    ThreadPoolTaskExecutor heartbeatExecutor() {
        return pool("heartbeat-", 2, 512);
    }

    private ThreadPoolTaskExecutor pool(String prefix, int threads, int capacity) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(capacity);
        executor.setThreadNamePrefix(prefix);
        return executor;
    }

    @Bean
    ThreadPoolTaskScheduler gatewayTaskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("gateway-timer-");
        return scheduler;
    }
}
