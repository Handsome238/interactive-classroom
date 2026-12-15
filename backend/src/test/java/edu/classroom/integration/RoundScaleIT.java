package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.classroom.answer.RoundService;
import edu.classroom.identity.SessionUser;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * 目标规模与并发面：单课堂 200 名学生开题冻结与集中提交（计划书 10.1 的基础负载），
 * 以及两个实例同时巡检到期轮次时只有一次转换。
 */
class RoundScaleIT extends RoundsTestSupport {
    @Autowired RoundService roundService;

    @Test
    void twoHundredStudentsCanBeFrozenAndSubmitConcurrently() throws Exception {
        int size = 200;
        String roomId = createRoom(size).get("roomId").asText();
        String questionId = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"))
                .get("questionId").asText();
        String roundId = draftRound(roomId, questionId, 120, true).get("roundId").asText();

        var students = new ArrayList<SessionUser>();
        for (int n = 0; n < size; n++) {
            var each = user("STUDENT");
            member(roomId, each, "JOINED");
            students.add(each);
        }
        write(HttpMethod.POST, "/rooms/" + roomId + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
                .andExpect(status().isOk());

        var opened = openRound(roomId, roundId);
        // 200 是 eligible_count 的契约上界（CHECK 0..200），冻结名单必须完整写入
        assertThat(opened.get("eligibleCount").asInt()).isEqualTo(size);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM round_eligibility WHERE round_id=?", Integer.class, roundId))
                .isEqualTo(size);

        var pool = Executors.newFixedThreadPool(32);
        try {
            var tasks = new ArrayList<Callable<Integer>>();
            for (var each : students) {
                tasks.add(() -> write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", each,
                        Map.of("selectedOptionIds", List.of("opt_a")), UUID.randomUUID())
                        .andReturn().getResponse().getStatus());
            }
            int accepted = 0;
            for (var future : pool.invokeAll(tasks, 120, TimeUnit.SECONDS)) accepted += future.get() == 201 ? 1 : 0;
            assertThat(accepted).isEqualTo(size);
        } finally { pool.shutdownNow(); }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer WHERE round_id=?", Integer.class, roundId))
                .isEqualTo(size);
        assertThat(eventCount(roomId, "ANSWER_ACCEPTED")).isEqualTo(size);
        assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT room_seq) FROM answer WHERE round_id=?", Integer.class, roundId))
                .isEqualTo(size);

        var stats = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/statistics", teacher, null, null));
        assertThat(stats.get("eligibleCount").asInt()).isEqualTo(size);
        assertThat(stats.get("submittedCount").asInt()).isEqualTo(size);
        assertThat(stats.get("correctCount").asInt()).isEqualTo(size);
        assertThat(stats.get("unansweredCount").asInt()).isZero();
        assertThat(stats.get("correctRate").asDouble()).isEqualTo(1.0);
        assertThat(stats.get("participationRate").asDouble()).isEqualTo(1.0);
        assertThat(stats.at("/optionCounts/0/count").asInt()).isEqualTo(size);
    }

    @Test
    void concurrentAutoCloseTransitionsTheRoundOnlyOnce() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 10, true).get("roundId").asText();
        openRound(roomId, roundId);
        jdbc.update("UPDATE question_round SET deadline_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE round_id=?",
                roundId);

        // 两个"实例"同时巡检：写锁串行化，只允许一次 OPEN→CLOSED
        var pool = Executors.newFixedThreadPool(2);
        var closed = new CopyOnWriteArrayList<Integer>();
        try {
            var tasks = new ArrayList<Callable<Void>>();
            for (int n = 0; n < 2; n++) tasks.add(() -> {
                closed.add(roundService.autoClose(UUID.fromString(roomId)));
                return null;
            });
            for (var future : pool.invokeAll(tasks, 30, TimeUnit.SECONDS)) future.get();
        } finally { pool.shutdownNow(); }

        assertThat(closed).hasSize(2);
        assertThat(closed.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
        assertThat(roundState(roundId)).isEqualTo("CLOSED");
        assertThat(eventCount(roomId, "ROUND_CLOSED")).isEqualTo(1);
    }
}
