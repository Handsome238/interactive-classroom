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
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(256);
        executor.setThreadNamePrefix("gateway-");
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
