package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/** API-07～11：题库、不可变版本、修订、归档与权限。 */
class QuestionIT extends RoundsTestSupport {

    @Test
    void createReadReviseArchiveKeepsHistory() throws Exception {
        String knowledge = knowledgePoint(teacher, "事务提交");
        var created = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"), knowledge);
        String questionId = created.get("questionId").asText();
        assertThat(created.get("version").asInt()).isEqualTo(1);
        assertThat(created.get("archived").asBoolean()).isFalse();
        assertThat(created.at("/question/stem").asText()).isEqualTo("请选择正确项");

        // 修订生成 version+1，旧版本内容不变（历史轮次继续引用原版本）。
        var update = new HashMap<String, Object>();
        update.put("expectedVersion", 1);
        update.put("question", Map.of(
                "type", "SINGLE", "stem", "修订后的题干",
                "options", List.of(Map.of("optionId", "opt_a", "text", "A"), Map.of("optionId", "opt_b", "text", "B")),
                "correctOptionIds", List.of("opt_b"), "explanation", "新解释", "knowledgePointId", knowledge));
        var revised = data(write(HttpMethod.PUT, "/questions/" + questionId, teacher, update, UUID.randomUUID())
                .andExpect(status().isOk()));
        assertThat(revised.get("version").asInt()).isEqualTo(2);
        assertThat(revised.at("/question/stem").asText()).isEqualTo("修订后的题干");

        var first = data(write(HttpMethod.GET, "/questions/" + questionId + "?version=1", teacher, null, null)
                .andExpect(status().isOk()));
        assertThat(first.at("/question/stem").asText()).isEqualTo("请选择正确项");
        assertThat(first.at("/question/correctOptionIds/0").asText()).isEqualTo("opt_a");

        var archived = data(write(HttpMethod.POST, "/questions/" + questionId + "/archive", teacher,
                Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk()));
        assertThat(archived.get("archived").asBoolean()).isTrue();
        assertThat(archived.get("version").asInt()).isEqualTo(2);

        // 默认列表只返回未归档题目；archived=true 才列出已归档项。
        var active = data(write(HttpMethod.GET, "/questions", teacher, null, null).andExpect(status().isOk()));
        assertThat(active.get("items")).isEmpty();
        var archivedPage = data(write(HttpMethod.GET, "/questions?archived=true", teacher, null, null).andExpect(status().isOk()));
        assertThat(archivedPage.get("items")).hasSize(1);
        assertThat(archivedPage.at("/items/0/questionId").asText()).isEqualTo(questionId);
    }

    @Test
    void validationAndAuthorizationAreEnforced() throws Exception {
        String knowledge = knowledgePoint(teacher, "权限");
        // 判断题必须使用 true/false 两个 optionId
        var bad = new HashMap<String, Object>();
        bad.put("type", "TRUE_FALSE");
        bad.put("stem", "判断题");
        bad.put("options", List.of(Map.of("optionId", "opt_a", "text", "对"), Map.of("optionId", "opt_b", "text", "错")));
        bad.put("correctOptionIds", List.of("opt_a"));
        bad.put("explanation", "解释");
        bad.put("knowledgePointId", knowledge);
        assertThat(errorCode(write(HttpMethod.POST, "/questions", teacher, bad, UUID.randomUUID())
                .andExpect(status().isUnprocessableEntity()))).isEqualTo("OPTION_INVALID");

        var created = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"), knowledge);
        String questionId = created.get("questionId").asText();
        // 其他教师既不能读取也不能修订
        write(HttpMethod.GET, "/questions/" + questionId, otherTeacher, null, null).andExpect(status().isNotFound());
        write(HttpMethod.PUT, "/questions/" + questionId, otherTeacher,
                Map.of("expectedVersion", 1, "question", Map.of("type", "SINGLE", "stem", "x",
                        "options", List.of(Map.of("optionId", "opt_a", "text", "A"), Map.of("optionId", "opt_b", "text", "B")),
                        "correctOptionIds", List.of("opt_a"), "explanation", "e", "knowledgePointId", knowledge)),
                UUID.randomUUID()).andExpect(status().isNotFound());
        // 学生不能使用题库
        write(HttpMethod.POST, "/questions", student, Map.of("type", "SINGLE", "stem", "s",
                "options", List.of(Map.of("optionId", "opt_a", "text", "A"), Map.of("optionId", "opt_b", "text", "B")),
                "correctOptionIds", List.of("opt_a"), "explanation", "e", "knowledgePointId", knowledge),
                UUID.randomUUID()).andExpect(status().isForbidden());
        // 版本冲突与不存在的版本
        assertThat(errorCode(write(HttpMethod.PUT, "/questions/" + questionId, teacher,
                Map.of("expectedVersion", 9, "question", Map.of("type", "SINGLE", "stem", "s",
                        "options", List.of(Map.of("optionId", "opt_a", "text", "A"), Map.of("optionId", "opt_b", "text", "B")),
                        "correctOptionIds", List.of("opt_a"), "explanation", "e", "knowledgePointId", knowledge)),
                UUID.randomUUID()).andExpect(status().isConflict()))).isEqualTo("VERSION_CONFLICT");
        write(HttpMethod.GET, "/questions/" + questionId + "?version=99", teacher, null, null).andExpect(status().isNotFound());
    }

    @Test
    void idempotentCreateReturnsOriginalQuestion() throws Exception {
        String knowledge = knowledgePoint(teacher, "幂等");
        int before = jdbc.queryForObject("SELECT COUNT(*) FROM question", Integer.class);
        UUID key = UUID.randomUUID();
        var body = Map.of("type", "SINGLE", "stem", "幂等题干",
                "options", List.of(Map.of("optionId", "opt_a", "text", "A"), Map.of("optionId", "opt_b", "text", "B")),
                "correctOptionIds", List.of("opt_a"), "explanation", "e", "knowledgePointId", knowledge);
        var first = data(write(HttpMethod.POST, "/questions", teacher, body, key).andExpect(status().isCreated()));
        var replay = write(HttpMethod.POST, "/questions", teacher, body, key)
                .andExpect(status().isOk())
                .andExpect(header().string("X-Idempotent-Replay", "true"));
        assertThat(data(replay).get("questionId").asText()).isEqualTo(first.get("questionId").asText());
        // 幂等重放不产生第二条题目；共享测试库可能已有其他用例的题目，因此用增量断言。
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM question", Integer.class)).isEqualTo(before + 1);
    }
}
