package edu.classroom.knowledge;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 诊断规则配置始终启用；与回放快照开关无关。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DiagnosisProperties.class)
public class DiagnosisConfiguration {
}
