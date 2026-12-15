package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.classroom.answer.RoundService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/** API-23～28：轮次状态机、冻结名单、稳定乱序、自动截止与二次测验校验。 */
class RoundIT extends RoundsTestSupport {
    @Autowired RoundService roundService;

    @Test
    void createOpenCloseRevealFlow() throws Exception {
        String roomId = startedRoom(10);
        member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String questionId = question.get("questionId").asText();

        var draft = draftRound(roomId, questionId, 60, true);
        String roundId = draft.get("roundId").asText();
        assertThat(draft.get("state").asText()).isEqualTo("DRAFT");
        assertThat(draft.get("eligibleCount").asInt()).isZero();
        // 学生看不到备题：读取 404，列表不含 DRAFT
        write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId, student, null, null)
                .andExpect(status().isNotFound());
        var hidden = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds", student, null, null));
        assertThat(hidden.get("items")).isEmpty();

        var opened = openRound(roomId, roundId);
        assertThat(opened.get("state").asText()).isEqualTo("OPEN");
        assertThat(opened.get("version").asInt()).isEqualTo(2);
        assertThat(opened.get("eligibleCount").asInt()).isEqualTo(1);
        assertThat(opened.get("deadlineAt").asText()).isNotBlank();
        assertThat(eventCount(roomId, "ROUND_CREATED")).isEqualTo(1);
        assertThat(eventCount(roomId, "ROUND_OPENED")).isEqualTo(1);

        // 教师始终能看标准答案；学生要等公布
        var teacherView = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId, teacher, null, null));
        assertThat(teacherView.at("/solution/correctOptionIds/0").asText()).isEqualTo("opt_a");
        var studentView = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId, student, null, null));
        assertThat(studentView.get("solution").isNull()).isTrue();
        assertThat(studentView.get("eligible").asBoolean()).isTrue();

        // 冻结的选项顺序被读取路径严格采用，且重复读取稳定
        String frozen = jdbc.queryForObject("SELECT option_order FROM round_eligibility WHERE round_id=? AND user_id=?",
                String.class, roundId, student.userId());
        List<?> order = mapper.readValue(frozen, List.class);
        assertThat(studentView.at("/options/0/optionId").asText()).isEqualTo(String.valueOf(order.get(0)));
        var again = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId, student, null, null));
        assertThat(again.at("/options/0/optionId").asText()).isEqualTo(String.valueOf(order.get(0)));

        // A 的恢复快照按 ROUND_OPENED 序号找到同一个轮次
        var snapshot = data(write(HttpMethod.GET, "/rooms/" + roomId + "/snapshot", student, null, null));
        assertThat(snapshot.at("/activeRound/roundId").asText()).isEqualTo(roundId);

        var closed = data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/close", teacher,
                Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk()));
        assertThat(closed.get("state").asText()).isEqualTo("CLOSED");
        assertThat(closed.get("version").asInt()).isEqualTo(3);
        assertThat(eventCount(roomId, "ROUND_CLOSED")).isEqualTo(1);

        var revealed = data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/reveal", teacher,
                Map.of("expectedVersion", 3), UUID.randomUUID()).andExpect(status().isOk()));
        assertThat(revealed.get("state").asText()).isEqualTo("REVEALED");
        assertThat(eventCount(roomId, "ROUND_REVEALED")).isEqualTo(1);

        var published = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId, student, null, null));
        assertThat(published.at("/solution/correctOptionIds/0").asText()).isEqualTo("opt_a");
        assertThat(published.at("/solution/explanation").asText()).isEqualTo("因为因此");
    }

    @Test
    void openRequiresRunningRoomAndNoOtherOpenRound() throws Exception {
        String roomId = createRoom(5).get("roomId").asText();
        member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String questionId = question.get("questionId").asText();
        String first = draftRound(roomId, questionId, 60, true).get("roundId").asText();
        String second = draftRound(roomId, questionId, 60, true).get("roundId").asText();

        // 课堂还未开始
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + first + "/open", teacher,
                Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ROOM_STATE_INVALID");

        write(HttpMethod.POST, "/rooms/" + roomId + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
                .andExpect(status().isOk());
        openRound(roomId, first);
        // 同一课堂最多一个 OPEN 轮次
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + second + "/open", teacher,
                Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ROUND_ALREADY_OPEN");
    }

    @Test
    void versionConflictsAndStateTransitionsAreReported() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 60, true).get("roundId").asText();

        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/open", teacher,
                Map.of("expectedVersion", 9), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("VERSION_CONFLICT");
        openRound(roomId, roundId);
        // 已经是 OPEN 的轮次再次发布
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/open", teacher,
                Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ROUND_ALREADY_OPEN");
        // OPEN 状态不能直接公布
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/reveal", teacher,
                Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ROUND_STATE_INVALID");
        // 关闭时版本落后
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/close", teacher,
                Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("VERSION_CONFLICT");
    }

    @Test
    void retestRequiresRevealedSourceWithSameKnowledgePointAndDifferentQuestion() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        String knowledge = knowledgePoint(teacher, "事务");
        var origin = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"), knowledge);
        String originId = origin.get("questionId").asText();
        String sourceRound = draftRound(roomId, originId, 60, true).get("roundId").asText();
        openRound(roomId, sourceRound);
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + sourceRound + "/close", teacher,
                Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk());
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + sourceRound + "/reveal", teacher,
                Map.of("expectedVersion", 3), UUID.randomUUID()).andExpect(status().isOk());

        // 同一道题不能作为自己的二次测验
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher, retestBody(originId, sourceRound),
                UUID.randomUUID()).andExpect(status().isUnprocessableEntity()))).isEqualTo("RETEST_INVALID");
        // 不同知识点不可配对
        var otherKnowledge = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"),
                knowledgePoint(teacher, "另一知识点"));
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher,
                retestBody(otherKnowledge.get("questionId").asText(), sourceRound), UUID.randomUUID())
                .andExpect(status().isUnprocessableEntity()))).isEqualTo("RETEST_INVALID");
        // 同知识点、不同题目成立
        var retest = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_b"), knowledge);
        var created = data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher,
                retestBody(retest.get("questionId").asText(), sourceRound), UUID.randomUUID())
                .andExpect(status().isCreated()));
        assertThat(created.get("sourceRoundId").asText()).isEqualTo(sourceRound);
    }

    @Test
    void retestRejectsUnrevealedSource() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        String knowledge = knowledgePoint(teacher, "未公布");
        var origin = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"), knowledge);
        String sourceRound = draftRound(roomId, origin.get("questionId").asText(), 60, true).get("roundId").asText();
        openRound(roomId, sourceRound);
        var retest = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_b"), knowledge);
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher,
                retestBody(retest.get("questionId").asText(), sourceRound), UUID.randomUUID())
                .andExpect(status().isUnprocessableEntity()))).isEqualTo("RETEST_INVALID");
    }

    @Test
    void archivedQuestionCannotStartANewRound() throws Exception {
        String roomId = startedRoom(5);
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String questionId = question.get("questionId").asText();
        write(HttpMethod.POST, "/questions/" + questionId + "/archive", teacher, Map.of("expectedVersion", 1),
                UUID.randomUUID()).andExpect(status().isOk());
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher,
                roundBody(questionId, null), UUID.randomUUID()).andExpect(status().isNotFound())))
                .isEqualTo("QUESTION_VERSION_NOT_FOUND");
    }

    @Test
    void automaticCloseTransitionsOnce() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 10, true).get("roundId").asText();
        openRound(roomId, roundId);
        jdbc.update("UPDATE question_round SET deadline_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE round_id=?",
                roundId);

        assertThat(roundService.autoClose(java.util.UUID.fromString(roomId))).isEqualTo(1);
        assertThat(roundState(roundId)).isEqualTo("CLOSED");
        assertThat(eventCount(roomId, "ROUND_CLOSED")).isEqualTo(1);
        // 第二个实例/下一轮巡检看到的状态已不是 OPEN，不会重复转换
        assertThat(roundService.autoClose(java.util.UUID.fromString(roomId))).isZero();
        assertThat(eventCount(roomId, "ROUND_CLOSED")).isEqualTo(1);
    }

    @Test
    void openFreezesOnlyJoinedStudents() throws Exception {
        String roomId = startedRoom(10);
        member(roomId, student, "JOINED");
        member(roomId, otherStudent, "LEFT");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 60, true).get("roundId").asText();
        var opened = openRound(roomId, roundId);
        assertThat(opened.get("eligibleCount").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM round_eligibility WHERE round_id=?", Integer.class, roundId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM round_eligibility WHERE round_id=? AND user_id=?",
                Integer.class, roundId, otherStudent.userId())).isZero();
    }

    @Test
    void idempotentRoundCreationSurvivesLaterValidationChanges() throws Exception {
        String roomId = startedRoom(5);
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        UUID key = UUID.randomUUID();
        var created = data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher,
                roundBody(question.get("questionId").asText(), null), key).andExpect(status().isCreated()));
        // 题目之后被归档：同键重放必须返回原结果，而不是因为"题目不可用"改判失败。
        write(HttpMethod.POST, "/questions/" + question.get("questionId").asText() + "/archive", teacher,
                Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isOk());
        var replay = data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher,
                roundBody(question.get("questionId").asText(), null), key).andExpect(status().isOk()));
        assertThat(replay.get("roundId").asText()).isEqualTo(created.get("roundId").asText());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM question_round WHERE room_id=?", Integer.class, roomId))
                .isEqualTo(1);
        assertThat(eventCount(roomId, "ROUND_CREATED")).isEqualTo(1);
    }

    @Test
    void creatingRoundAfterRoomEndedIsRejected() throws Exception {
        String roomId = startedRoom(5);
        write(HttpMethod.POST, "/rooms/" + roomId + "/end", teacher, Map.of("expectedVersion", 2), UUID.randomUUID())
                .andExpect(status().isOk());
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher,
                roundBody(question.get("questionId").asText(), null), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ROOM_ENDED");
    }

    @Test
    void endingTheRoomClosesTheOpenRoundAndStillAllowsReveal() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 60, true).get("roundId").asText();
        openRound(roomId, roundId);
        var answer = submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());

        // A 的结课路径调用 RoundClosure：OPEN→CLOSED，但不公布答案
        write(HttpMethod.POST, "/rooms/" + roomId + "/end", teacher, Map.of("expectedVersion", 2), UUID.randomUUID())
                .andExpect(status().isOk());
        assertThat(roundState(roundId)).isEqualTo("CLOSED");
        assertThat(roundVersion(roundId)).isEqualTo(3);

        // 结课后仍允许公布已截止题目（接口文档 2.5），学生随后看到答案与判分
        var revealed = data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/reveal", teacher,
                Map.of("expectedVersion", 3), UUID.randomUUID()).andExpect(status().isOk()));
        assertThat(revealed.get("state").asText()).isEqualTo("REVEALED");
        var me = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers/me", student, null, null));
        assertThat(me.at("/answer/answerId").asText()).isEqualTo(answer.get("answerId").asText());
        assertThat(me.at("/answer/isCorrect").asBoolean()).isTrue();
        // 结课后的课堂不能再发新题
        assertThat(errorCode(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher,
                roundBody(question.get("questionId").asText(), null), UUID.randomUUID()).andExpect(status().isConflict())))
                .isEqualTo("ROOM_ENDED");
    }

    private int roundVersion(String roundId) {
        return jdbc.queryForObject("SELECT version FROM question_round WHERE round_id=?", Integer.class, roundId);
    }

    private Map<String, Object> retestBody(String questionId, String sourceRoundId) {
        var body = roundBody(questionId, sourceRoundId);
        return body;
    }

    private Map<String, Object> roundBody(String questionId, String sourceRoundId) {
        var body = new HashMap<String, Object>();
        body.put("questionId", questionId);
        body.put("questionVersion", 1);
        body.put("durationSeconds", 60);
        body.put("shuffleOptions", true);
        body.put("sourceRoundId", sourceRoundId);
        return body;
    }
}
