package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/** API-29/30/32：唯一作答、幂等、截止竞争、明细分页与权限。 */
class AnswerIT extends RoundsTestSupport {

    @Test
    void firstAnswerWinsAndReceiptIsQueryable() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student, otherStudent), 60);
        String roomId = ctx[0], roundId = ctx[1];

        var answer = submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());
        assertThat(answer.get("isCorrect").isNull()).isTrue();
        assertThat(answer.get("roomSeq").asText()).isNotBlank();
        String answerId = answer.get("answerId").asText();

        var me = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers/me", student, null, null));
        assertThat(me.at("/answer/answerId").asText()).isEqualTo(answerId);
        assertThat(me.at("/answer/isCorrect").isNull()).isTrue();
        // 没作答的学生得到 answer:null，而不是 404
        var empty = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers/me",
                otherStudent, null, null));
        assertThat(empty.get("answer").isNull()).isTrue();

        // 教师明细能看到真实判分
        var page = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", teacher, null, null));
        assertThat(page.get("items")).hasSize(1);
        assertThat(page.at("/items/0/userId").asText()).isEqualTo(student.userId());
        assertThat(page.at("/items/0/answer/isCorrect").asBoolean()).isTrue();
        assertThat(page.at("/items/0/displayName").asText()).isNotBlank();

        // 公布后学生能查到自己的判分
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/close", teacher,
                Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk());
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/reveal", teacher,
                Map.of("expectedVersion", 3), UUID.randomUUID()).andExpect(status().isOk());
        var revealed = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers/me",
                student, null, null));
        assertThat(revealed.at("/answer/isCorrect").asBoolean()).isTrue();
    }

    @Test
    void sameKeyReplayAndSameOptionsReturnTheOriginalReceipt() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        String roomId = ctx[0], roundId = ctx[1];
        UUID key = UUID.randomUUID();
        var first = submit(roomId, roundId, student, List.of("opt_a"), key);
        String answerId = first.get("answerId").asText();

        // 同键重放：200 + X-Idempotent-Replay，回执完全一致
        var replay = write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student,
                Map.of("selectedOptionIds", List.of("opt_a")), key)
                .andExpect(status().isOk())
                .andExpect(header().string("X-Idempotent-Replay", "true"));
        assertThat(data(replay).get("answerId").asText()).isEqualTo(answerId);

        // 不同键、相同选项：逻辑重复成功，返回原回执
        var duplicate = write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student,
                Map.of("selectedOptionIds", List.of("opt_a")), UUID.randomUUID())
                .andExpect(status().isOk());
        assertThat(data(duplicate).get("answerId").asText()).isEqualTo(answerId);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer WHERE round_id=?", Integer.class, roundId))
                .isEqualTo(1);
        assertThat(eventCount(roomId, "ANSWER_ACCEPTED")).isEqualTo(1);
    }

    @Test
    void reorderedOptionsReplayWithoutConsumingSubmissionQuota() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        var question = question(teacher, "MULTIPLE", List.of("a", "b", "c"), List.of("a", "b"));
        String roundId = draftRound(roomId, question.path("questionId").asText(), 60, false).path("roundId").asText();
        openRound(roomId, roundId);
        String path = "/rooms/" + roomId + "/rounds/" + roundId + "/answers";
        UUID key = UUID.randomUUID();
        var first = data(write(HttpMethod.POST, path, student, Map.of("selectedOptionIds", List.of("b", "a")), key)
                .andExpect(status().isCreated()));
        for (int i = 0; i < 12; i++) {
            var replay = data(write(HttpMethod.POST, path, student, Map.of("selectedOptionIds", List.of("a", "b")),
                    i < 6 ? key : UUID.randomUUID()).andExpect(status().isOk()));
            assertThat(replay).isEqualTo(first);
        }
        var changed = Map.of("selectedOptionIds", List.of("a", "c"));
        assertThat(errorCode(write(HttpMethod.POST, path, student, changed, key).andExpect(status().isConflict())))
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(errorCode(write(HttpMethod.POST, path, student, changed, UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ANSWER_ALREADY_SUBMITTED");
        assertThat(eventCount(roomId, "ANSWER_ACCEPTED")).isOne();
    }

    @Test
    void changingTheAnswerIsRejected() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        submit(ctx[0], ctx[1], student, List.of("opt_a"), UUID.randomUUID());
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + ctx[0] + "/rounds/" + ctx[1] + "/answers", student,
                Map.of("selectedOptionIds", List.of("opt_b")), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ANSWER_ALREADY_SUBMITTED");
    }

    @Test
    void deadlineRejectsNewAnswersButKeepsCompletedReceipts() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student, otherStudent), 60);
        String roomId = ctx[0], roundId = ctx[1];
        UUID key = UUID.randomUUID();
        submit(roomId, roundId, student, List.of("opt_a"), key);
        // 直接把截止时间移到过去，模拟"自动任务尚未运行、但时间已过"
        jdbc.update("UPDATE question_round SET deadline_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE round_id=?",
                roundId);

        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", otherStudent,
                Map.of("selectedOptionIds", List.of("opt_a")), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ROUND_CLOSED");

        // 已成功提交的请求在截止后用原键重试仍返回原回执
        var replay = data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student,
                Map.of("selectedOptionIds", List.of("opt_a")), key).andExpect(status().isOk()));
        assertThat(replay.get("answerId").asText()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer WHERE round_id=?", Integer.class, roundId)).isEqualTo(1);
    }

    @Test
    void optionAndEligibilityValidation() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        String roomId = ctx[0], roundId = ctx[1];
        // 选项不属于冻结版本
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student,
                Map.of("selectedOptionIds", List.of("opt_zzz")), UUID.randomUUID()).andExpect(status().isUnprocessableEntity())))
                .isEqualTo("OPTION_INVALID");
        // 单选必须恰好一项
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student,
                Map.of("selectedOptionIds", List.of("opt_a", "opt_b")), UUID.randomUUID())
                .andExpect(status().isUnprocessableEntity()))).isEqualTo("OPTION_INVALID");
        // 开题后才加入的学生不在冻结名单中
        var late = user("STUDENT");
        member(roomId, late, "JOINED");
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", late,
                Map.of("selectedOptionIds", List.of("opt_a")), UUID.randomUUID()).andExpect(status().isForbidden())))
                .isEqualTo("NOT_ELIGIBLE");
        // 教师不是作答者
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", teacher,
                Map.of("selectedOptionIds", List.of("opt_a")), UUID.randomUUID()).andExpect(status().isForbidden());
        // 学生不能看全班明细
        write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student, null, null)
                .andExpect(status().isForbidden());
    }

    @Test
    void answerEventAndOutboxCommitTogether() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        String roomId = ctx[0], roundId = ctx[1];
        int outboxBefore = jdbc.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class);
        var answer = submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());

        var eventSeq = jdbc.queryForObject("SELECT room_seq FROM room_event WHERE room_id=? AND event_type='ANSWER_ACCEPTED'",
                Long.class, roomId);
        assertThat(answer.get("roomSeq").asText()).isEqualTo(String.valueOf(eventSeq));
        assertThat(jdbc.queryForObject("SELECT room_seq FROM answer WHERE answer_id=?",
                Long.class, answer.get("answerId").asText())).isEqualTo(eventSeq);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isEqualTo(outboxBefore + 1);
        // 事件载荷中的判分是教师可见的真值
        String payload = jdbc.queryForObject("SELECT payload FROM room_event WHERE room_id=? AND event_type='ANSWER_ACCEPTED'",
                String.class, roomId);
        // MySQL 的 JSON 列会重新排版对象，断言字段值而不是原始文本。
        assertThat(mapper.readTree(payload).at("/answer/isCorrect").asBoolean()).isTrue();
    }

    @Test
    void detailPaginationIsStable() throws Exception {
        String roomId = startedRoom(10);
        var a = user("STUDENT");
        var b = user("STUDENT");
        var c = user("STUDENT");
        for (var each : List.of(a, b, c)) member(roomId, each, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 60, false).get("roundId").asText();
        openRound(roomId, roundId);
        submit(roomId, roundId, a, List.of("opt_a"), UUID.randomUUID());
        submit(roomId, roundId, b, List.of("opt_b"), UUID.randomUUID());
        submit(roomId, roundId, c, List.of("opt_a"), UUID.randomUUID());

        var firstPage = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers?limit=2",
                teacher, null, null));
        assertThat(firstPage.get("items")).hasSize(2);
        String cursor = firstPage.get("nextCursor").asText();
        assertThat(cursor).isNotBlank();
        var secondPage = data(write(HttpMethod.GET,
                "/rooms/" + roomId + "/rounds/" + roundId + "/answers?limit=2&cursor=" + cursor, teacher, null, null));
        assertThat(secondPage.get("items")).hasSize(1);
        assertThat(secondPage.get("nextCursor").isNull()).isTrue();
        assertThat(secondPage.get("items")).isNotEmpty();
    }
}

