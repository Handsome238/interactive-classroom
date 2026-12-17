package edu.classroom.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** T11 / I14：阈值边界与空分母属于纯规则，按 0、4、5 份样本与 59/60/79/80% 精确核对。 */
class DiagnosisRulesTest {
    private static final DiagnosisRules.Thresholds STANDARD = new DiagnosisRules.Thresholds(5, 0.60, 0.80);

    @Test
    void emptySampleIsInsufficientWithNullRateAndNeverCountsAsWrong() {
        var outcome = DiagnosisRules.evaluate(0, 0, STANDARD);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.INSUFFICIENT);
        assertThat(outcome.correctRate()).isNull();
        assertThat(outcome.reason()).contains("尚无有效作答").contains("未作答不计为作答错误");
    }

    @Test
    void fourSamplesStayInsufficientEvenWhenAllCorrect() {
        var outcome = DiagnosisRules.evaluate(4, 4, STANDARD);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.INSUFFICIENT);
        assertThat(outcome.correctRate()).isEqualTo(1.0);
        assertThat(outcome.reason()).contains("仅4份有效作答");
    }

    @Test
    void fiveSamplesSwitchToRulesAndSixtyPercentConsolidates() {
        var outcome = DiagnosisRules.evaluate(5, 3, STANDARD);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.CONSOLIDATE);
        assertThat(outcome.reason()).contains("5份有效作答").contains("60%");
    }

    @Test
    void fiftyNinePercentReviewsButSixtyConsolidates() {
        assertThat(DiagnosisRules.evaluate(100, 59, STANDARD).status()).isEqualTo(DiagnosisRules.Status.REVIEW);
        assertThat(DiagnosisRules.evaluate(100, 60, STANDARD).status()).isEqualTo(DiagnosisRules.Status.CONSOLIDATE);
    }

    @Test
    void seventyNineConsolidatesButEightyIsStable() {
        assertThat(DiagnosisRules.evaluate(100, 79, STANDARD).status()).isEqualTo(DiagnosisRules.Status.CONSOLIDATE);
        assertThat(DiagnosisRules.evaluate(100, 80, STANDARD).status()).isEqualTo(DiagnosisRules.Status.STABLE);
        assertThat(DiagnosisRules.evaluate(5, 4, STANDARD).status()).isEqualTo(DiagnosisRules.Status.STABLE);
    }

    @Test
    void lowRateReviews() {
        var outcome = DiagnosisRules.evaluate(10, 5, STANDARD);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.REVIEW);
        assertThat(outcome.correctRate()).isEqualTo(0.5);
        assertThat(outcome.reason()).contains("50%").contains("重讲");
    }

    @Test
    void configuredThresholdsChangeClassification() {
        // 样本门槛降到 1 后，2 份样本不再算不足；分界改成 55%/70% 后 50% 命中 REVIEW。
        var custom = new DiagnosisRules.Thresholds(1, 0.55, 0.70);
        var outcome = DiagnosisRules.evaluate(2, 1, custom);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.REVIEW);
        assertThat(DiagnosisRules.evaluate(2, 1, STANDARD).status()).isEqualTo(DiagnosisRules.Status.INSUFFICIENT);

        // 同一份 80% 数据：默认阈值下是 STABLE，分界升到 90% 后变成 CONSOLIDATE。
        var raised = new DiagnosisRules.Thresholds(1, 0.40, 0.90);
        assertThat(DiagnosisRules.evaluate(10, 8, STANDARD).status()).isEqualTo(DiagnosisRules.Status.STABLE);
        assertThat(DiagnosisRules.evaluate(10, 8, raised).status()).isEqualTo(DiagnosisRules.Status.CONSOLIDATE);
    }

    @Test
    void reasonMentionsConfiguredMinimum() {
        var custom = new DiagnosisRules.Thresholds(8, 0.60, 0.80);
        assertThat(DiagnosisRules.evaluate(3, 3, custom).reason()).contains("少于8份");
        assertThat(DiagnosisRules.evaluate(0, 0, custom).reason()).contains("少于8份");
    }

    @Test
    void invalidThresholdsAreRejected() {
        assertThatThrownBy(() -> new DiagnosisRules.Thresholds(0, 0.60, 0.80)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DiagnosisRules.Thresholds(5, 0.80, 0.60)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DiagnosisRules.Thresholds(5, 0.60, 1.20)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void percentKeepsFractionsOnlyWhenNeeded() {
        assertThat(DiagnosisRules.percent(0.75)).isEqualTo("75%");
        assertThat(DiagnosisRules.percent(0.5)).isEqualTo("50%");
        assertThat(DiagnosisRules.percent(2.0 / 3)).isEqualTo("66.7%");
        assertThat(DiagnosisRules.percent(0.0)).isEqualTo("0%");
        assertThat(DiagnosisRules.percent(null)).isEqualTo("—");
    }

    @Test
    void impossibleCountsAreRejected() {
        assertThatThrownBy(() -> DiagnosisRules.evaluate(3, 4, STANDARD)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiagnosisRules.evaluate(-1, 0, STANDARD)).isInstanceOf(IllegalArgumentException.class);
    }
}
