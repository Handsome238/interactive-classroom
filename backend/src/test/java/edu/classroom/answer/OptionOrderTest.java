package edu.classroom.answer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OptionOrderTest {
    private final OptionOrder order = new OptionOrder("unit-test-seed");
    private final String round = UUID.randomUUID().toString();
    private final String student = UUID.randomUUID().toString();

    @Test
    void orderIsStableForSameStudentAndRound() {
        List<String> options = List.of("opt_a", "opt_b", "opt_c", "opt_d");
        var first = order.order(options, student, round, true);
        for (int i = 0; i < 20; i++) {
            assertThat(order.order(new ArrayList<>(options), student, round, true)).isEqualTo(first);
        }
        assertThat(first).containsExactlyInAnyOrderElementsOf(options);
    }

    @Test
    void orderIsIndependentOfInputOrder() {
        List<String> options = new ArrayList<>(List.of("opt_a", "opt_b", "opt_c", "opt_d", "opt_e"));
        var expected = order.order(options, student, round, true);
        Collections.shuffle(options, new Random(7));
        assertThat(order.order(options, student, round, true)).isEqualTo(expected);
    }

    @Test
    void differentStudentsGetIndependentOrders() {
        List<String> options = List.of("opt_a", "opt_b", "opt_c", "opt_d", "opt_e");
        var baseline = order.order(options, student, round, true);
        int different = 0;
        // 固定学生标识：同一 seed 下结果可复现，不依赖随机 UUID。
        for (int i = 0; i < 10; i++) {
            if (!order.order(options, "student-" + i, round, true).equals(baseline)) different++;
        }
        assertThat(different).isGreaterThan(5);
    }

    @Test
    void shuffleDisabledKeepsCanonicalOrder() {
        List<String> options = List.of("true", "false");
        assertThat(order.order(options, student, round, false)).containsExactly("true", "false");
    }

    @Test
    void twoOptionsStillProduceAPermutation() {
        List<String> options = List.of("opt_a", "opt_b");
        var ordered = order.order(options, student, round, true);
        assertThat(ordered).hasSize(2).containsExactlyInAnyOrderElementsOf(options);
    }

    @Test
    void blankSeedIsRejectedSoInstancesCannotDivergeSilently() {
        assertThatThrownBy(() -> new OptionOrder(" ")).isInstanceOf(IllegalStateException.class);
    }
}
