package edu.classroom.integration;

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

/** API-44：只用已公布轮次、未答不算错、四档阈值与候选题筛选（T11/I14）。 */
class DiagnosticsIT extends ClassroomIntegrationSupport {
    @Autowired EventAppender eventAppender;
    @Autowired ClassroomWriter classroomWriter;
    private ReplayFixtures fixtures;

    @BeforeEach
    void fixtures() {
        fixtures = new ReplayFixtures(jdbc, mapper, transactions, classroomWriter, eventAppender);
    }

    @Test
    void fewerThanFiveSamplesStayInsufficientAndUnrevealedRoundsAreIgnored() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 4);
        String point = fixtures.knowledgePoint(teacher.userId(), "事务与幂等");
        String question = fixtures.question(teacher.userId(), point, "事务提交后何时返回成功", "2026-01-01 00:00:01");
        String round = fixtures.round(roomId, question, ids(students), null);
        fixtures.open(roomId, round);
        fixtures.answer(roomId, round, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(1).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(2).userId(), List.of("b"), false);
        fixtures.answer(roomId, round, students.get(3).userId(), List.of("a"), true);
        fixtures.close(roomId, round);
        fixtures.reveal(roomId, round);

        String diagnostics = "/api/v1/rooms/" + roomId + "/diagnostics";
        mvc.perform(get(diagnostics).with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.roomId").value(roomId))
            .andExpect(jsonPath("$.data.throughSeq").value(Long.toString(seq(roomId))))
            .andExpect(jsonPath("$.data.ruleVersion").value("diag-v1"))
            .andExpect(jsonPath("$.data.items.length()").value(1))
            .andExpect(jsonPath("$.data.items[0].knowledgePointId").value(point))
            .andExpect(jsonPath("$.data.items[0].name").value("事务与幂等"))
            .andExpect(jsonPath("$.data.items[0].roundCount").value(1))
            .andExpect(jsonPath("$.data.items[0].responseCount").value(4))
            .andExpect(jsonPath("$.data.items[0].correctCount").value(3))
            .andExpect(jsonPath("$.data.items[0].correctRate").value(0.75))
            .andExpect(jsonPath("$.data.items[0].participantCount").value(4))
            .andExpect(jsonPath("$.data.items[0].status").value("INSUFFICIENT"))
            .andExpect(jsonPath("$.data.items[0].reason").value(org.hamcrest.Matchers.containsString("少于5份")));

        // 同一知识点再开一轮但不公布：样本与轮次数都不应增加。
        String second = fixtures.round(roomId, question, ids(students), null);
        fixtures.open(roomId, second);
        fixtures.answer(roomId, second, students.get(0).userId(), List.of("a"), true);
        fixtures.close(roomId, second);

        mvc.perform(get(diagnostics).with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].roundCount").value(1))
            .andExpect(jsonPath("$.data.items[0].responseCount").value(4));
    }

    @Test
    void fiveSamplesAtEightyPercentAreStable() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 5);
        String point = fixtures.knowledgePoint(teacher.userId(), "截止竞争");
        String question = fixtures.question(teacher.userId(), point, "截止边界如何判定", "2026-01-01 00:00:01");
        String round = fixtures.round(roomId, question, ids(students), null);
        fixtures.open(roomId, round);
        for (int index = 0; index < 4; index++) {
            fixtures.answer(roomId, round, students.get(index).userId(), List.of("a"), true);
        }
        fixtures.answer(roomId, round, students.get(4).userId(), List.of("b"), false);
        fixtures.close(roomId, round);
        fixtures.reveal(roomId, round);

        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].responseCount").value(5))
            .andExpect(jsonPath("$.data.items[0].correctRate").value(0.8))
            .andExpect(jsonPath("$.data.items[0].status").value("STABLE"));
    }

    @Test
    void emptyClassroomReportsNoItemsInsteadOfZeroSamples() throws Exception {
        String roomId = startedRoom();
        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.throughSeq").value(Long.toString(seq(roomId))))
            .andExpect(jsonPath("$.data.items.length()").value(0));
    }

    @Test
    void recommendationsUseSamePointUnusedUnarchivedAndOrderByCreation() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 5);
        String point = fixtures.knowledgePoint(teacher.userId(), "幂等键");
        String used = fixtures.question(teacher.userId(), point, "已用题目", "2026-01-01 00:00:00");
        String first = fixtures.question(teacher.userId(), point, "候选题1", "2026-01-01 00:00:03");
        String second = fixtures.question(teacher.userId(), point, "候选题2", "2026-01-01 00:00:04");
        String third = fixtures.question(teacher.userId(), point, "候选题3", "2026-01-01 00:00:05");
        String archived = fixtures.question(teacher.userId(), point, "已归档", "2026-01-01 00:00:06");
        fixtures.archive(archived);
        String otherPoint = fixtures.knowledgePoint(teacher.userId(), "其他知识点");
        fixtures.question(teacher.userId(), otherPoint, "别的知识点", "2026-01-01 00:00:07");
        // 另一名教师的题目即使同知识点名称也不应混入推荐。
        String foreignPoint = fixtures.knowledgePoint(otherTeacher.userId(), "幂等键");
        fixtures.question(otherTeacher.userId(), foreignPoint, "他人题目", "2026-01-01 00:00:08");

        String round = fixtures.round(roomId, used, ids(students), null);
        fixtures.open(roomId, round);
        fixtures.answer(roomId, round, students.get(0).userId(), List.of("a"), true);
        fixtures.close(roomId, round);
        fixtures.reveal(roomId, round);

        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].recommendedQuestionIds.length()").value(3))
            .andExpect(jsonPath("$.data.items[0].recommendedQuestionIds[0]").value(first))
            .andExpect(jsonPath("$.data.items[0].recommendedQuestionIds[1]").value(second))
            .andExpect(jsonPath("$.data.items[0].recommendedQuestionIds[2]").value(third));
    }

    @Test
    void onlyTheOwningTeacherCanReadDiagnostics() throws Exception {
        String roomId = startedRoom();
        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(otherTeacher)))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(student)))
            .andExpect(status().isForbidden());
    }

    @Test
    void unansweredStudentsAreNotCountedAsWrong() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 6);
        String point = fixtures.knowledgePoint(teacher.userId(), "未作答");
        String question = fixtures.question(teacher.userId(), point, "未作答不计错", "2026-01-01 00:00:01");
        String round = fixtures.round(roomId, question, ids(students), null);
        fixtures.open(roomId, round);
        // 6 人获得资格，5 人作答（4 人正确），第 6 人未作答；分母只算有效作答的 5 份。
        fixtures.answer(roomId, round, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(1).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(2).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(3).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(4).userId(), List.of("b"), false);
        fixtures.close(roomId, round);
        fixtures.reveal(roomId, round);

        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].responseCount").value(5))
            .andExpect(jsonPath("$.data.items[0].correctCount").value(4))
            .andExpect(jsonPath("$.data.items[0].correctRate").value(0.8))
            .andExpect(jsonPath("$.data.items[0].participantCount").value(5))
            .andExpect(jsonPath("$.data.items[0].status").value("STABLE"));
    }

    @Test
    void emptyDenominatorReturnsNullCorrectRate() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 3);
        String point = fixtures.knowledgePoint(teacher.userId(), "空分母");
        String question = fixtures.question(teacher.userId(), point, "无人作答", "2026-01-01 00:00:01");
        String round = fixtures.round(roomId, question, ids(students), null);
        fixtures.open(roomId, round);
        fixtures.close(roomId, round);
        fixtures.reveal(roomId, round);

        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items.length()").value(1))
            .andExpect(jsonPath("$.data.items[0].responseCount").value(0))
            .andExpect(jsonPath("$.data.items[0].correctCount").value(0))
            .andExpect(jsonPath("$.data.items[0].correctRate").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$.data.items[0].participantCount").value(0))
            .andExpect(jsonPath("$.data.items[0].status").value("INSUFFICIENT"));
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
