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
import org.springframework.test.context.TestPropertySource;

/** 验证 app.diagnosis.* 真正驱动诊断：样本门槛、分界与规则版本都来自配置。 */
@TestPropertySource(properties = {
    "app.diagnosis.rule-version=diag-test",
    "app.diagnosis.min-responses=2",
    "app.diagnosis.review-below=0.60",
    "app.diagnosis.consolidate-below=0.90"
})
class DiagnosisConfigurationIT extends ClassroomIntegrationSupport {
    @Autowired EventAppender eventAppender;
    @Autowired ClassroomWriter classroomWriter;
    private ReplayFixtures fixtures;

    @BeforeEach
    void fixtures() {
        fixtures = new ReplayFixtures(jdbc, mapper, transactions, classroomWriter, eventAppender);
    }

    @Test
    void thresholdsAndRuleVersionComeFromConfiguration() throws Exception {
        String roomId = createRoom(200).get("roomId").asText();
        write(HttpMethod.POST, "/rooms/" + roomId + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
            .andExpect(status().isOk());
        var students = new ArrayList<SessionUser>();
        for (int index = 0; index < 2; index++) {
            var user = user("STUDENT");
            member(roomId, user, "JOINED");
            students.add(user);
        }
        String point = fixtures.knowledgePoint(teacher.userId(), "配置化诊断");
        String question = fixtures.question(teacher.userId(), point, "配置阈值", "2026-01-01 00:00:01");
        String round = fixtures.round(roomId, question, students.stream().map(SessionUser::userId).toList(), null);
        fixtures.open(roomId, round);
        fixtures.answer(roomId, round, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(1).userId(), List.of("b"), false);
        fixtures.close(roomId, round);
        fixtures.reveal(roomId, round);

        // 2 份样本：默认配置是 INSUFFICIENT；本测试配置 min-responses=2、60%/90% 下 50% 判为 REVIEW。
        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.ruleVersion").value("diag-test"))
            .andExpect(jsonPath("$.data.items[0].responseCount").value(2))
            .andExpect(jsonPath("$.data.items[0].correctRate").value(0.5))
            .andExpect(jsonPath("$.data.items[0].status").value("REVIEW"));
    }
}
