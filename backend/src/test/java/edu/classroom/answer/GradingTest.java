package edu.classroom.answer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class GradingTest {
    @Test
    void singleChoiceRequiresTheExactOption() {
        assertThat(Grading.correct(List.of("opt_a"), List.of("opt_a"))).isTrue();
        assertThat(Grading.correct(List.of("opt_b"), List.of("opt_a"))).isFalse();
    }

    @Test
    void multipleChoiceHasNoPartialCredit() {
        assertThat(Grading.correct(List.of("opt_a", "opt_c"), List.of("opt_a", "opt_c"))).isTrue();
        // 顺序不影响判定：集合语义
        assertThat(Grading.correct(List.of("opt_c", "opt_a"), List.of("opt_a", "opt_c"))).isTrue();
        // 少选、多选、错选都不是正确
        assertThat(Grading.correct(List.of("opt_a"), List.of("opt_a", "opt_c"))).isFalse();
        assertThat(Grading.correct(List.of("opt_a", "opt_b", "opt_c"), List.of("opt_a", "opt_c"))).isFalse();
        assertThat(Grading.correct(List.of("opt_a", "opt_b"), List.of("opt_a", "opt_c"))).isFalse();
    }

    @Test
    void emptySelectionIsNeverCorrect() {
        assertThat(Grading.correct(List.of(), List.of("opt_a"))).isFalse();
        assertThat(Grading.correct(List.of(), List.of())).isTrue();
    }
}
