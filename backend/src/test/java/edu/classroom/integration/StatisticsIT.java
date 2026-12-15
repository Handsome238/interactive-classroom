package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/** API-31：统计口径、空样本、minSeq 覆盖与权限。 */
class StatisticsIT extends RoundsTestSupport {

    private Map<String, Object> statistics(String roomId, String roundId) throws Exception {
        var body = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/statistics", teacher, null, null)
                .andExpect(status().isOk()));
        @SuppressWarnings("unchecked")
        Map<String, Object> map = mapper.convertValue(body, Map.class);
        return map;
    }

    @Test
    void countsAndRatesFollowTheContract() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student, otherStudent), 60);
        String roomId = ctx[0], roundId = ctx[1];
        submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());
        submit(roomId, roundId, otherStudent, List.of("opt_b"), UUID.randomUUID());

        var stats = statistics(roomId, roundId);
        assertThat(stats.get("eligibleCount")).isEqualTo(2);
        assertThat(stats.get("submittedCount")).isEqualTo(2);
        assertThat(stats.get("correctCount")).isEqualTo(1);
        assertThat(stats.get("unansweredCount")).isEqualTo(0);
        assertThat((Double) stats.get("correctRate")).isEqualTo(0.5);
        assertThat((Double) stats.get("participationRate")).isEqualTo(1.0);
        assertThat(stats.get("freshness")).isEqualTo("LIVE");
        assertThat(stats.get("throughSeq")).isNotNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> optionCounts = (List<Map<String, Object>>) stats.get("optionCounts");
        assertThat(optionCounts).hasSize(2);
        assertThat(optionCounts.get(0).get("optionId")).isEqualTo("opt_a");
        assertThat(optionCounts.get(0).get("count")).isEqualTo(1);
        assertThat(optionCounts.get(1).get("optionId")).isEqualTo("opt_b");
        assertThat(optionCounts.get(1).get("count")).isEqualTo(1);
    }

    @Test
    void emptySampleReturnsNullCorrectRateButRealParticipation() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student, otherStudent), 60);
        var stats = statistics(ctx[0], ctx[1]);
        assertThat(stats.get("submittedCount")).isEqualTo(0);
        assertThat(stats.get("correctCount")).isEqualTo(0);
        assertThat(stats.get("unansweredCount")).isEqualTo(2);
        assertThat(stats.get("correctRate")).isNull();
        assertThat((Double) stats.get("participationRate")).isEqualTo(0.0);
    }

    @Test
    void zeroEligibleStudentsReturnNullRates() throws Exception {
        String roomId = startedRoom(5);
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 60, true).get("roundId").asText();
        openRound(roomId, roundId);
        var stats = statistics(roomId, roundId);
        assertThat(stats.get("eligibleCount")).isEqualTo(0);
        assertThat(stats.get("correctRate")).isNull();
        assertThat(stats.get("participationRate")).isNull();
    }

    @Test
    void multiSelectOptionCountsCanExceedSubmittedStudents() throws Exception {
        String roomId = startedRoom(10);
        member(roomId, student, "JOINED");
        member(roomId, otherStudent, "JOINED");
        var question = question(teacher, "MULTIPLE", List.of("opt_a", "opt_b", "opt_c"), List.of("opt_a", "opt_b"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 60, false).get("roundId").asText();
        openRound(roomId, roundId);
        submit(roomId, roundId, student, List.of("opt_a", "opt_b"), UUID.randomUUID());
        submit(roomId, roundId, otherStudent, List.of("opt_a", "opt_c"), UUID.randomUUID());

        var stats = statistics(roomId, roundId);
        assertThat(stats.get("submittedCount")).isEqualTo(2);
        assertThat(stats.get("correctCount")).isEqualTo(1); // 多选按完整集合判定，无部分得分
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> optionCounts = (List<Map<String, Object>>) stats.get("optionCounts");
        int sum = optionCounts.stream().mapToInt(entry -> (Integer) entry.get("count")).sum();
        assertThat(sum).isEqualTo(4); // 2 人各选 2 项：选项次数 4 > 提交人数 2
    }

    @Test
    void minSeqMustBeCoveredAndCursorAheadIsRejected() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        String roomId = ctx[0], roundId = ctx[1];
        var answer = submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());

        var covered = data(write(HttpMethod.GET,
                "/rooms/" + roomId + "/rounds/" + roundId + "/statistics?minSeq=" + answer.get("roomSeq").asText(),
                teacher, null, null).andExpect(status().isOk()));
        assertThat(new java.math.BigInteger(covered.get("throughSeq").asText()))
                .isGreaterThanOrEqualTo(new java.math.BigInteger(answer.get("roomSeq").asText()));

        assertThat(errorCode(write(HttpMethod.GET,
                "/rooms/" + roomId + "/rounds/" + roundId + "/statistics?minSeq=999999999998",
                teacher, null, null).andExpect(status().isConflict()))).isEqualTo("CURSOR_AHEAD");
        write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/statistics?minSeq=not-a-seq",
                teacher, null, null).andExpect(status().isBadRequest());
    }

    @Test
    void statisticsAreTeacherOnly() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        write(HttpMethod.GET, "/rooms/" + ctx[0] + "/rounds/" + ctx[1] + "/statistics", student, null, null)
                .andExpect(status().isForbidden());
        write(HttpMethod.GET, "/rooms/" + ctx[0] + "/rounds/" + ctx[1] + "/statistics", otherTeacher, null, null)
                .andExpect(status().isForbidden());
    }

    @Test
    void throughSeqAdvancesWithEachAcceptedAnswer() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student, otherStudent), 60);
        String roomId = ctx[0], roundId = ctx[1];
        long before = new java.math.BigInteger(statistics(roomId, roundId).get("throughSeq").toString()).longValue();
        var answer = submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());
        long after = new java.math.BigInteger(statistics(roomId, roundId).get("throughSeq").toString()).longValue();
        assertThat(after).isGreaterThan(before);
        assertThat(after).isGreaterThanOrEqualTo(Long.parseLong(answer.get("roomSeq").asText()));
    }
}
