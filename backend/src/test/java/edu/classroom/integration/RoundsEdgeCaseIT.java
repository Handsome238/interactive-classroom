package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/** 分页、过滤、DRAFT 可见性与 LEFT 之后的历史访问权。 */
class RoundsEdgeCaseIT extends RoundsTestSupport {

    @Test
    void questionsPaginateAndFilterByKnowledgePoint() throws Exception {
        String knowledgeA = knowledgePoint(teacher, "知识点A-" + UUID.randomUUID());
        String knowledgeB = knowledgePoint(teacher, "知识点B-" + UUID.randomUUID());
        for (int n = 0; n < 3; n++) questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"), knowledgeA);
        for (int n = 0; n < 2; n++) questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"), knowledgeB);

        var filtered = data(write(HttpMethod.GET, "/questions?knowledgePointId=" + knowledgeA, teacher, null, null)
                .andExpect(status().isOk()));
        assertThat(filtered.get("items")).hasSize(3);
        assertThat(filtered.get("nextCursor").isNull()).isTrue();

        // 分页：两页拼起来等于全集，且游标不重复
        var first = data(write(HttpMethod.GET, "/questions?limit=2", teacher, null, null).andExpect(status().isOk()));
        assertThat(first.get("items")).hasSize(2);
        String cursor = first.get("nextCursor").asText();
        assertThat(cursor).isNotBlank();
        var seen = new HashSet<String>();
        first.get("items").forEach(item -> seen.add(item.get("questionId").asText()));
        var page = first;
        while (!page.get("nextCursor").isNull()) {
            page = data(write(HttpMethod.GET, "/questions?limit=2&cursor=" + page.get("nextCursor").asText(),
                    teacher, null, null).andExpect(status().isOk()));
            page.get("items").forEach(item -> seen.add(item.get("questionId").asText()));
        }
        // 题库是共享测试库，只断言分页没有丢项/重项：seen 大小等于总条数
        int total = jdbc.queryForObject("SELECT COUNT(*) FROM question WHERE owner_id=? AND archived=FALSE",
                Integer.class, teacher.userId());
        assertThat(seen).hasSize(total);
    }

    @Test
    void teacherSeesDraftsButStudentsDoNotAndRoundsPaginate() throws Exception {
        String roomId = startedRoom(10);
        member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String first = draftRound(roomId, question.get("questionId").asText(), 60, true).get("roundId").asText();
        String second = draftRound(roomId, question.get("questionId").asText(), 60, true).get("roundId").asText();
        openRound(roomId, first);

        var teacherPage = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds", teacher, null, null));
        assertThat(teacherPage.get("items")).hasSize(2); // 教师能看到 DRAFT + OPEN
        var studentPage = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds", student, null, null));
        assertThat(studentPage.get("items")).hasSize(1);
        assertThat(studentPage.at("/items/0/roundId").asText()).isEqualTo(first);
        assertThat(second).isNotBlank();
    }

    @Test
    void studentWhoLeftKeepsReadingTheirOwnHistory() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        String roomId = ctx[0], roundId = ctx[1];
        var answer = submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());
        write(HttpMethod.POST, "/rooms/" + roomId + "/leave", student, null, UUID.randomUUID())
                .andExpect(status().isOk());
        // 离开后仍可读本人历史作答与轮次（回放权），但不能继续提交
        var me = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers/me", student, null, null)
                .andExpect(status().isOk()));
        assertThat(me.at("/answer/answerId").asText()).isEqualTo(answer.get("answerId").asText());
        write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId, student, null, null).andExpect(status().isOk());
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student,
                Map.of("selectedOptionIds", List.of("opt_b")), UUID.randomUUID()).andExpect(status().isForbidden());
    }

    @Test
    void multipleChoiceAcceptsSeveralOptionsAndGradesTheWholeSet() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        var question = question(teacher, "MULTIPLE", List.of("opt_a", "opt_b", "opt_c"), List.of("opt_a", "opt_c"));
        String roundId = draftRound(roomId, question.get("questionId").asText(), 60, false).get("roundId").asText();
        openRound(roomId, roundId);

        var partial = submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());
        assertThat(partial.get("isCorrect").isNull()).isTrue();
        var page = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", teacher, null, null));
        // 少选不算对：多选按完整集合判定，没有部分得分
        assertThat(page.at("/items/0/answer/isCorrect").asBoolean()).isFalse();
        assertThat(page.at("/items/0/answer/selectedOptionIds")).hasSize(1);
    }
}
