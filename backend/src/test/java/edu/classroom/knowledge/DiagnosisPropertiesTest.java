package edu.classroom.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 默认值与阈值换算：属性对象只负责把配置交给规则，不在判定里再读环境。 */
class DiagnosisPropertiesTest {
    @Test
    void defaultsMatchThePlanRuleVersionAndBoundaries() {
        var properties = new DiagnosisProperties();
        assertThat(properties.getRuleVersion()).isEqualTo("diag-v1");
        assertThat(properties.thresholds()).isEqualTo(new DiagnosisRules.Thresholds(5, 0.60, 0.80));
        assertThat(properties.isThresholdsOrdered()).isTrue();
    }

    @Test
    void changedValuesArePassedThrough() {
        var properties = new DiagnosisProperties();
        properties.setRuleVersion("diag-v2");
        properties.setMinResponses(3);
        properties.setReviewBelow(0.50);
        properties.setConsolidateBelow(0.90);
        var thresholds = properties.thresholds();
        assertThat(thresholds.minResponses()).isEqualTo(3);
        assertThat(thresholds.reviewBelow()).isEqualTo(0.50);
        assertThat(thresholds.consolidateBelow()).isEqualTo(0.90);
    }

    @Test
    void reversedBoundariesFailTheStartupAssertion() {
        var properties = new DiagnosisProperties();
        properties.setReviewBelow(0.80);
        properties.setConsolidateBelow(0.60);
        assertThat(properties.isThresholdsOrdered()).isFalse();
    }
}
