package edu.classroom.observability;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 观测模块自己的调度开关：实例存活心跳需要定时任务。
 * 与实时模块的调度配置互不依赖——关闭 outbox/补偿任务时看板仍要能统计健康实例数。
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class ObservabilitySchedulingConfiguration {
}
