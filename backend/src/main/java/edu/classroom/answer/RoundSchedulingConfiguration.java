package edu.classroom.answer;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 自动截止的调度开关。测试环境把 app.rounds.auto-close-enabled 设为 false，
 * 验证用例直接调用 RoundService.autoClose 取得确定性结果。
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "app.rounds.auto-close-enabled", havingValue = "true", matchIfMissing = true)
public class RoundSchedulingConfiguration {
}
