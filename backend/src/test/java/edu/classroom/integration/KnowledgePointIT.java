package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/** API-05/06：教师自己的知识点目录、同键重放、同名冲突与权限隔离。 */
class KnowledgePointIT extends ClassroomIntegrationSupport {
    @Test
    void createListAndReplayWithTheSameIdempotencyKey() throws Exception {
        var key = UUID.randomUUID();
        var body = Map.of("name", "事务与幂等", "description", "理解重复请求与一次业务生效的区别");
        var created = write(HttpMethod.POST, "/knowledge-points", teacher, body, key)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.code").value("OK"))
            .andExpect(jsonPath("$.data.name").value("事务与幂等"))
            .andExpect(jsonPath("$.data.description").value("理解重复请求与一次业务生效的区别"));
        String id = data(created).get("knowledgePointId").asText();

        write(HttpMethod.POST, "/knowledge-points", teacher, body, key)
            .andExpect(status().isOk())
            .andExpect(header().string("X-Idempotent-Replay", "true"))
            .andExpect(jsonPath("$.data.knowledgePointId").value(id));

        mvc.perform(get("/api/v1/knowledge-points").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items.length()").value(1))
            .andExpect(jsonPath("$.data.items[0].knowledgePointId").value(id))
            .andExpect(jsonPath("$.data.items[0].name").value("事务与幂等"));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_point WHERE owner_id=?", Integer.class,
            teacher.userId())).isEqualTo(1);
    }

    @Test
    void knowledgePointsAreScopedToTheirOwner() throws Exception {
        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", "共享名称"), UUID.randomUUID())
            .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/knowledge-points").with(as(otherTeacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items.length()").value(0));

        // 另一名教师可以使用同名知识点：唯一约束是 (owner_id,name)。
        write(HttpMethod.POST, "/knowledge-points", otherTeacher, Map.of("name", "共享名称"), UUID.randomUUID())
            .andExpect(status().isCreated());
    }

    @Test
    void duplicateNameForTheSameTeacherIsAConflict() throws Exception {
        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", "幂等"), UUID.randomUUID())
            .andExpect(status().isCreated());

        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", "幂等"), UUID.randomUUID())
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("KNOWLEDGE_DUPLICATE"));
    }

    @Test
    void descriptionIsOptionalAndDefaultsToEmpty() throws Exception {
        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", "只给名称"), UUID.randomUUID())
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.description").value(""));
    }

    @Test
    void studentsCannotReadOrCreateAndInvalidFieldsAreRejected() throws Exception {
        mvc.perform(get("/api/v1/knowledge-points").with(as(student)))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        write(HttpMethod.POST, "/knowledge-points", student, Map.of("name", "越权"), UUID.randomUUID())
            .andExpect(status().isForbidden());

        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", " "), UUID.randomUUID())
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", "x".repeat(81)), UUID.randomUUID())
            .andExpect(status().isBadRequest());

        // 未知字段必须拒绝，便于尽早发现前后端契约不一致。
        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", "含未知字段", "unknown", 1), UUID.randomUUID())
            .andExpect(status().isBadRequest());
    }

    @Test
    void listIsOrderedByName() throws Exception {
        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", "B 知识点"), UUID.randomUUID())
            .andExpect(status().isCreated());
        write(HttpMethod.POST, "/knowledge-points", teacher, Map.of("name", "A 知识点"), UUID.randomUUID())
            .andExpect(status().isCreated());

        var result = mvc.perform(get("/api/v1/knowledge-points").with(as(teacher)))
            .andExpect(status().isOk())
            .andReturn();
        var items = mapper.readTree(result.getResponse().getContentAsByteArray()).at("/data/items");
        assertThat(items.get(0).get("name").asText()).isEqualTo("A 知识点");
        assertThat(items.get(1).get("name").asText()).isEqualTo("B 知识点");
    }
}
