package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.classroom.answer.AnswerFacts;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * 交付给 G 的只读事实入口：诊断与二次测验依赖这几个查询算出分子分母与配对样本。
 * 这里按 G 的实际用法验证：已公布轮次、冻结名单、作答事实与计数。
 */
class AnswerFactsIT extends RoundsTestSupport {
    @Autowired AnswerFacts facts;

    @Test
    void exposesFrozenRosterFactsAndTalliesForRevealedRounds() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student, otherStudent), 60);
        String roomId = ctx[0], roundId = ctx[1];
        UUID round = UUID.fromString(roundId);

        submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());
        submit(roomId, roundId, otherStudent, List.of("opt_b"), UUID.randomUUID());

        // 冻结名单是分母：两人都被冻结，即使只有一人答对
        assertThat(facts.frozenStudentIds(round)).containsExactlyInAnyOrder(student.userId(), otherStudent.userId());
        assertThat(facts.tally(round).submitted()).isEqualTo(2);
        assertThat(facts.tally(round).correct()).isEqualTo(1);

        var list = facts.facts(java.util.UUID.fromString(roomId), List.of(round));
        assertThat(list).hasSize(2);
        assertThat(list).extracting(AnswerFacts.Fact::userId)
                .containsExactlyInAnyOrder(student.userId(), otherStudent.userId());
        assertThat(list).filteredOn(AnswerFacts.Fact::correct).hasSize(1);

        // 诊断只使用已公布轮次：未公布前为空，公布后出现
        assertThat(facts.revealedRoundIds(UUID.fromString(roomId))).doesNotContain(roundId);
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/close", teacher,
                Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk());
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/reveal", teacher,
                Map.of("expectedVersion", 3), UUID.randomUUID()).andExpect(status().isOk());
        assertThat(facts.revealedRoundIds(UUID.fromString(roomId))).contains(roundId);

        var roundFacts = facts.round(UUID.fromString(roomId), round).orElseThrow();
        assertThat(roundFacts.state()).isEqualTo("REVEALED");
        assertThat(roundFacts.eligibleCount()).isEqualTo(2);
        assertThat(roundFacts.knowledgePointId()).isNotBlank();
    }

    @Test
    void unknownRoundAndEmptyInputAreHandledWithoutThrowing() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        assertThat(facts.facts(UUID.fromString(ctx[0]), List.of())).isEmpty();
        assertThat(facts.round(UUID.fromString(ctx[0]), UUID.randomUUID())).isEmpty();
        assertThat(facts.tally(UUID.randomUUID()).submitted()).isZero();
    }
}
