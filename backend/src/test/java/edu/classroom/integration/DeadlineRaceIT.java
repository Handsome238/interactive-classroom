package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/** T02/T03 的并发面：不同学生并发提交、同一键并发重试都只产生一条正式答案。 */
class DeadlineRaceIT extends RoundsTestSupport {

    @Test
    void concurrentSubmissionsFromDifferentStudentsAllPersistWithUniqueSequences() throws Exception {
        var students = List.of(user("STUDENT"), user("STUDENT"), user("STUDENT"), user("STUDENT"), user("STUDENT"));
        String[] ctx = openedSingleChoiceRound(students, 60);
        String roomId = ctx[0], roundId = ctx[1];

        var pool = Executors.newFixedThreadPool(students.size());
        try {
            var tasks = new ArrayList<Callable<String>>();
            for (var each : students) {
                tasks.add(() -> submit(roomId, roundId, each, List.of("opt_a"), UUID.randomUUID()).get("answerId").asText());
            }
            var answerIds = new ArrayList<String>();
            for (var future : pool.invokeAll(tasks)) answerIds.add(future.get(30, TimeUnit.SECONDS));
            assertThat(answerIds).doesNotContainNull().doesNotHaveDuplicates();
        } finally { pool.shutdownNow(); }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer WHERE round_id=?", Integer.class, roundId))
                .isEqualTo(students.size());
        assertThat(eventCount(roomId, "ANSWER_ACCEPTED")).isEqualTo(students.size());
        // 课堂序号唯一且连续推进
        var seqs = jdbc.queryForList("SELECT room_seq FROM answer WHERE round_id=? ORDER BY room_seq", Long.class, roundId);
        assertThat(new HashSet<>(seqs)).hasSize(students.size());
        var stats = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/statistics", teacher, null, null));
        assertThat(stats.get("submittedCount").asInt()).isEqualTo(students.size());
        assertThat(stats.get("correctCount").asInt()).isEqualTo(students.size());
    }

    @Test
    void concurrentRetriesOfTheSameKeyProduceOneAnswer() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        String roomId = ctx[0], roundId = ctx[1];
        UUID key = UUID.randomUUID();

        var pool = Executors.newFixedThreadPool(4);
        var answerIds = new CopyOnWriteArrayList<String>();
        try {
            var tasks = new ArrayList<Callable<Void>>();
            for (int n = 0; n < 4; n++) tasks.add(() -> {
                var response = write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student,
                        Map.of("selectedOptionIds", List.of("opt_a")), key).andReturn().getResponse();
                assertThat(response.getStatus()).isIn(200, 201);
                answerIds.add(mapper.readTree(response.getContentAsByteArray()).at("/data/answerId").asText());
                return null;
            });
            for (var future : pool.invokeAll(tasks)) future.get(30, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }

        // 四次并发重试必须命中同一条答案：回执一致而不是互不相同。
        assertThat(answerIds).hasSize(4);
        assertThat(new HashSet<>(answerIds)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer WHERE round_id=?", Integer.class, roundId)).isEqualTo(1);
        assertThat(eventCount(roomId, "ANSWER_ACCEPTED")).isEqualTo(1);
    }
}

