package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import edu.classroom.identity.SessionUser;
import edu.classroom.shared.event.EventAppender;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/** API-45：只按两次均作答的学生配对，无共同样本返回 null，非法二次测验返回 422（I15）。 */
class RetestComparisonIT extends ClassroomIntegrationSupport {
    @Autowired EventAppender eventAppender;
    @Autowired ClassroomWriter classroomWriter;
    private ReplayFixtures fixtures;

    @BeforeEach
    void fixtures() {
        fixtures = new ReplayFixtures(jdbc, mapper, transactions, classroomWriter, eventAppender);
    }

    @Test
    void comparesOnlyStudentsWhoAnsweredBothRounds() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 5);
        String point = fixtures.knowledgePoint(teacher.userId(), "事务与幂等");
        String sourceQuestion = fixtures.question(teacher.userId(), point, "原题", "2026-01-01 00:00:01");
        String source = fixtures.round(roomId, sourceQuestion, ids(students), null);
        fixtures.open(roomId, source);
        fixtures.answer(roomId, source, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, source, students.get(1).userId(), List.of("a"), true);
        fixtures.answer(roomId, source, students.get(2).userId(), List.of("b"), false);
        fixtures.answer(roomId, source, students.get(3).userId(), List.of("b"), false);
        fixtures.close(roomId, source);
        fixtures.reveal(roomId, source);

        String retestQuestion = fixtures.question(teacher.userId(), point, "同知识点新题", "2026-01-01 00:00:02");
        String retest = fixtures.round(roomId, retestQuestion, ids(students), source);
        fixtures.open(roomId, retest);
        fixtures.answer(roomId, retest, students.get(2).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(3).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(4).userId(), List.of("b"), false);
        fixtures.close(roomId, retest);
        fixtures.reveal(roomId, retest);

        mvc.perform(get("/api/v1/rooms/" + roomId + "/rounds/" + retest + "/comparison").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.retestRoundId").value(retest))
            .andExpect(jsonPath("$.data.sourceRoundId").value(source))
            .andExpect(jsonPath("$.data.matchedCount").value(2))
            .andExpect(jsonPath("$.data.beforeRate").value(0.0))
            .andExpect(jsonPath("$.data.afterRate").value(1.0))
            .andExpect(jsonPath("$.data.changePercentagePoints").value(100.0))
            .andExpect(jsonPath("$.data.interpretation").value(org.hamcrest.Matchers.containsString("2名学生")));
    }

    @Test
    void matchesTheTeamSixStudentSample() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 6);
        String point = fixtures.knowledgePoint(teacher.userId(), "幂等键");
        String sourceQuestion = fixtures.question(teacher.userId(), point, "原题：重复提交", "2026-01-01 00:00:01");
        // 原轮次冻结 5 人（第 6 人开题后才加入）：5 人全答，3 人正确，正确率 60%。
        String source = fixtures.round(roomId, sourceQuestion, ids(students.subList(0, 5)), null);
        fixtures.open(roomId, source);
        fixtures.answer(roomId, source, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, source, students.get(1).userId(), List.of("a"), true);
        fixtures.answer(roomId, source, students.get(2).userId(), List.of("a"), true);
        fixtures.answer(roomId, source, students.get(3).userId(), List.of("b"), false);
        fixtures.answer(roomId, source, students.get(4).userId(), List.of("b"), false);
        fixtures.close(roomId, source);
        fixtures.reveal(roomId, source);

        String retestQuestion = fixtures.question(teacher.userId(), point, "二测：同一请求键", "2026-01-01 00:00:02");
        String retest = fixtures.round(roomId, retestQuestion, ids(students), source);
        fixtures.open(roomId, retest);
        // 二测 6 人全答：原 5 人中 4 人正确（s4 仍错）+ 新同学正确，全班 5/6。
        fixtures.answer(roomId, retest, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(1).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(2).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(3).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(4).userId(), List.of("b"), false);
        fixtures.answer(roomId, retest, students.get(5).userId(), List.of("a"), true);
        fixtures.close(roomId, retest);
        fixtures.reveal(roomId, retest);

        mvc.perform(get("/api/v1/rooms/" + roomId + "/rounds/" + retest + "/comparison").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.matchedCount").value(5))
            .andExpect(jsonPath("$.data.beforeRate").value(0.6))
            .andExpect(jsonPath("$.data.afterRate").value(0.8))
            .andExpect(jsonPath("$.data.changePercentagePoints").value(20.0))
            .andExpect(jsonPath("$.data.interpretation").value(org.hamcrest.Matchers.containsString("5名学生两次均作答")));

        // 共同作答名单：两轮都有答案的是 s1..s5；s6 只有二测答案，不计入配对。
        var matched = jdbc.queryForList("""
            SELECT s.user_id FROM answer s JOIN answer r ON r.user_id=s.user_id AND r.round_id=?
            WHERE s.round_id=? ORDER BY s.user_id
            """, String.class, retest, source);
        assertThat(matched).containsExactlyInAnyOrderElementsOf(ids(students.subList(0, 5)));

        // 两轮诊断合计 11 份样本（5 + 6）、8 份正确（3 + 5）。
        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items.length()").value(1))
            .andExpect(jsonPath("$.data.items[0].roundCount").value(2))
            .andExpect(jsonPath("$.data.items[0].responseCount").value(11))
            .andExpect(jsonPath("$.data.items[0].correctCount").value(8))
            .andExpect(jsonPath("$.data.items[0].correctRate").value(org.hamcrest.Matchers.closeTo(8.0 / 11, 0.0001)))
            .andExpect(jsonPath("$.data.items[0].participantCount").value(6))
            .andExpect(jsonPath("$.data.items[0].status").value("CONSOLIDATE"));
    }

    @Test
    void noCommonSampleKeepsRatesNull() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 4);
        String point = fixtures.knowledgePoint(teacher.userId(), "回放");
        String source = fixtures.round(roomId, fixtures.question(teacher.userId(), point, "原题", "2026-01-01 00:00:01"),
            ids(students), null);
        fixtures.open(roomId, source);
        fixtures.answer(roomId, source, students.get(0).userId(), List.of("a"), true);
        fixtures.close(roomId, source);
        fixtures.reveal(roomId, source);

        String retest = fixtures.round(roomId, fixtures.question(teacher.userId(), point, "新题", "2026-01-01 00:00:02"),
            ids(students), source);
        fixtures.open(roomId, retest);
        fixtures.answer(roomId, retest, students.get(1).userId(), List.of("a"), true);
        fixtures.close(roomId, retest);
        fixtures.reveal(roomId, retest);

        mvc.perform(get("/api/v1/rooms/" + roomId + "/rounds/" + retest + "/comparison").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.matchedCount").value(0))
            .andExpect(jsonPath("$.data.beforeRate").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$.data.changePercentagePoints").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void rejectsRoundsThatAreNotAValidRetest() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 3);
        String point = fixtures.knowledgePoint(teacher.userId(), "知识点A");
        String otherPoint = fixtures.knowledgePoint(teacher.userId(), "知识点B");
        String question = fixtures.question(teacher.userId(), point, "原题", "2026-01-01 00:00:01");
        String source = fixtures.round(roomId, question, ids(students), null);
        fixtures.open(roomId, source);
        fixtures.close(roomId, source);
        fixtures.reveal(roomId, source);

        String url = "/api/v1/rooms/" + roomId + "/rounds/";
        // 原轮次没有 sourceRoundId。
        mvc.perform(get(url + source + "/comparison").with(as(teacher)))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.code").value("RETEST_INVALID"));

        // 二次测验尚未公布（已截止但未 reveal）；同一课堂同时只允许一个 OPEN 轮次。
        String unrevealed = fixtures.round(roomId, fixtures.question(teacher.userId(), point, "新题1", "2026-01-01 00:00:02"),
            ids(students), source);
        fixtures.open(roomId, unrevealed);
        fixtures.close(roomId, unrevealed);
        mvc.perform(get(url + unrevealed + "/comparison").with(as(teacher)))
            .andExpect(status().isUnprocessableEntity());

        // 使用同一道题。
        String sameQuestion = fixtures.round(roomId, question, ids(students), source);
        fixtures.open(roomId, sameQuestion);
        fixtures.close(roomId, sameQuestion);
        fixtures.reveal(roomId, sameQuestion);
        mvc.perform(get(url + sameQuestion + "/comparison").with(as(teacher)))
            .andExpect(status().isUnprocessableEntity());

        // 不同知识点。
        String differentPoint = fixtures.round(roomId, fixtures.question(teacher.userId(), otherPoint, "别的题", "2026-01-01 00:00:03"),
            ids(students), source);
        fixtures.open(roomId, differentPoint);
        fixtures.close(roomId, differentPoint);
        fixtures.reveal(roomId, differentPoint);
        mvc.perform(get(url + differentPoint + "/comparison").with(as(teacher)))
            .andExpect(status().isUnprocessableEntity());

        // 不存在的轮次与越权访问。
        mvc.perform(get(url + UUID.randomUUID() + "/comparison").with(as(teacher)))
            .andExpect(status().isUnprocessableEntity());
        mvc.perform(get(url + source + "/comparison").with(as(student)))
            .andExpect(status().isForbidden());
        mvc.perform(get(url + source + "/comparison").with(as(otherTeacher)))
            .andExpect(status().isForbidden());
    }

    private String startedRoom() throws Exception {
        String roomId = createRoom(200).get("roomId").asText();
        write(HttpMethod.POST, "/rooms/" + roomId + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
            .andExpect(status().isOk());
        return roomId;
    }

    private List<SessionUser> students(String roomId, int count) {
        var list = new ArrayList<SessionUser>();
        for (int index = 0; index < count; index++) {
            var user = user("STUDENT");
            member(roomId, user, "JOINED");
            list.add(user);
        }
        return list;
    }

    private List<String> ids(List<SessionUser> users) {
        return users.stream().map(SessionUser::userId).toList();
    }
}
