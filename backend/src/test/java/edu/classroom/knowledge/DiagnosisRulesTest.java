package edu.classroom.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** T11 / I14：阈值边界与空分母属于纯规则，按 0、4、5 份样本与 59/60/79/80% 精确核对。 */
class DiagnosisRulesTest {
    @Test
    void emptySampleIsInsufficientWithNullRateAndNeverCountsAsWrong() {
        var outcome = DiagnosisRules.evaluate(0, 0);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.INSUFFICIENT);
        assertThat(outcome.correctRate()).isNull();
        assertThat(outcome.reason()).contains("尚无有效作答").contains("未作答不计为作答错误");
    }

    @Test
    void fourSamplesStayInsufficientEvenWhenAllCorrect() {
        var outcome = DiagnosisRules.evaluate(4, 4);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.INSUFFICIENT);
        assertThat(outcome.correctRate()).isEqualTo(1.0);
        assertThat(outcome.reason()).contains("仅4份有效作答");
    }

    @Test
    void fiveSamplesSwitchToRulesAndSixtyPercentConsolidates() {
        var outcome = DiagnosisRules.evaluate(5, 3);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.CONSOLIDATE);
        assertThat(outcome.reason()).contains("5份有效作答").contains("60%");
    }

    @Test
    void fiftyNinePercentReviewsButSixtyConsolidates() {
        assertThat(DiagnosisRules.evaluate(100, 59).status()).isEqualTo(DiagnosisRules.Status.REVIEW);
        assertThat(DiagnosisRules.evaluate(100, 60).status()).isEqualTo(DiagnosisRules.Status.CONSOLIDATE);
    }

    @Test
    void seventyNineConsolidatesButEightyIsStable() {
        assertThat(DiagnosisRules.evaluate(100, 79).status()).isEqualTo(DiagnosisRules.Status.CONSOLIDATE);
        assertThat(DiagnosisRules.evaluate(100, 80).status()).isEqualTo(DiagnosisRules.Status.STABLE);
        assertThat(DiagnosisRules.evaluate(5, 4).status()).isEqualTo(DiagnosisRules.Status.STABLE);
    }

    @Test
    void lowRateReviews() {
        var outcome = DiagnosisRules.evaluate(10, 5);
        assertThat(outcome.status()).isEqualTo(DiagnosisRules.Status.REVIEW);
        assertThat(outcome.correctRate()).isEqualTo(0.5);
        assertThat(outcome.reason()).contains("50%").contains("重讲");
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
        assertThatThrownBy(() -> DiagnosisRules.evaluate(3, 4)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiagnosisRules.evaluate(-1, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
