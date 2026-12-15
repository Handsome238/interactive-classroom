package edu.classroom.question;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static edu.classroom.question.QuestionModels.*;

class QuestionRulesTest {
    private static final UUID KNOWLEDGE = UUID.randomUUID();

    private static Write write(Type type, List<Option> options, List<String> correct) {
        return new Write(type, "题干", options, correct, "解释", KNOWLEDGE);
    }

    private static Option option(String id) { return new Option(id, "选项 " + id); }

    @Test
    void singleChoiceNeedsExactlyOneCorrectOption() {
        assertThat(QuestionRules.normalize(write(Type.SINGLE, List.of(option("opt_a"), option("opt_b")), List.of("opt_b"))))
                .containsExactly("opt_b");
        assertInvalid(write(Type.SINGLE, List.of(option("opt_a"), option("opt_b")), List.of("opt_a", "opt_b")));
    }

    @Test
    void multipleChoiceAcceptsASubsetAndKeepsItSorted() {
        var options = List.of(option("opt_c"), option("opt_a"), option("opt_b"));
        assertThat(QuestionRules.normalize(write(Type.MULTIPLE, options, List.of("opt_c", "opt_a"))))
                .containsExactly("opt_a", "opt_c");
    }

    @Test
    void trueFalseMustUseTheTwoFixedOptionIds() {
        assertThat(QuestionRules.normalize(write(Type.TRUE_FALSE, List.of(option("true"), option("false")), List.of("true"))))
                .containsExactly("true");
        assertInvalid(write(Type.TRUE_FALSE, List.of(option("opt_a"), option("opt_b")), List.of("opt_a")));
        assertInvalid(write(Type.TRUE_FALSE, List.of(option("true"), option("false")), List.of("true", "false")));
    }

    @Test
    void correctOptionMustBelongToTheOptionList() {
        assertInvalid(write(Type.SINGLE, List.of(option("opt_a"), option("opt_b")), List.of("opt_c")));
    }

    @Test
    void duplicateOptionIdsAndDuplicateCorrectIdsAreRejected() {
        assertInvalid(write(Type.SINGLE, List.of(option("opt_a"), option("opt_a")), List.of("opt_a")));
        assertInvalid(write(Type.MULTIPLE, List.of(option("opt_a"), option("opt_b")), List.of("opt_a", "opt_a")));
    }

    @Test
    void twoOptionsAreTheMinimum() {
        assertInvalid(write(Type.SINGLE, List.of(option("opt_a")), List.of("opt_a")));
    }

    private static void assertInvalid(Write input) {
        assertThatThrownBy(() -> QuestionRules.normalize(input))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code())
                .isEqualTo(ErrorCode.OPTION_INVALID);
    }
}
