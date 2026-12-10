package edu.classroom.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** I15：只按两次均作答的学生配对计算，无共同样本时三个比率都为 null。 */
class RetestCalculatorTest {
    @Test
    void noMatchedSampleLeavesRatesNull() {
        var result = RetestCalculator.evaluate(0, 0, 0);
        assertThat(result.matchedCount()).isZero();
        assertThat(result.beforeRate()).isNull();
        assertThat(result.afterRate()).isNull();
        assertThat(result.changePercentagePoints()).isNull();
        assertThat(result.interpretation()).contains("没有学生两次均作答");
    }

    @Test
    void comparesOnlyTheMatchedSample() {
        var result = RetestCalculator.evaluate(120, 60, 90);
        assertThat(result.matchedCount()).isEqualTo(120);
        assertThat(result.beforeRate()).isEqualTo(0.5);
        assertThat(result.afterRate()).isEqualTo(0.75);
        assertThat(result.changePercentagePoints()).isEqualTo(25.0);
        assertThat(result.interpretation()).contains("120名学生").contains("50%").contains("75%").contains("25个百分点");
    }

    @Test
    void decreaseIsReportedAsNegativePoints() {
        var result = RetestCalculator.evaluate(10, 8, 3);
        assertThat(result.changePercentagePoints()).isEqualTo(-50.0);
        assertThat(result.interpretation()).contains("降低50个百分点");
    }

    @Test
    void unchangedRateProducesZeroPoints() {
        var result = RetestCalculator.evaluate(4, 2, 2);
        assertThat(result.changePercentagePoints()).isEqualTo(0.0);
        assertThat(result.interpretation()).contains("两次正确率相同");
    }

    @Test
    void fractionRatesAreRoundedToOneDecimalPoint() {
        var result = RetestCalculator.evaluate(3, 1, 2);
        assertThat(result.beforeRate()).isEqualTo(1.0 / 3);
        assertThat(result.afterRate()).isEqualTo(2.0 / 3);
        assertThat(result.changePercentagePoints()).isEqualTo(33.3);
        assertThat(result.interpretation()).contains("33.3%").contains("66.7%");
    }

    @Test
    void interpretationStaysWithinContractLength() {
        var result = RetestCalculator.evaluate(200, 1, 199);
        assertThat(result.interpretation().length()).isBetween(1, 500);
    }
}
