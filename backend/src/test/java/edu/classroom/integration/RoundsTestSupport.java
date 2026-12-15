package edu.classroom.integration;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.SessionUser;
import java.util.*;
import org.springframework.http.HttpMethod;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B 模块集成测试的公共步骤：知识点与题目（G 的接口未实现前用真实表建立）、
 * 课堂开课、建轮次与发题。所有步骤都走真实 HTTP 接口，不用替身业务实现。
 */
abstract class RoundsTestSupport extends ClassroomIntegrationSupport {
    protected String knowledgePoint(SessionUser owner, String name) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO knowledge_point(knowledge_point_id,owner_id,name) VALUES(?,?,?)", id, owner.userId(), name);
        return id;
    }

    protected JsonNode question(SessionUser owner, String type, List<String> optionIds, List<String> correct)
            throws Exception {
        String knowledge = knowledgePoint(owner, "知识点-" + UUID.randomUUID());
        var options = optionIds.stream().map(id -> (Object) Map.of("optionId", id, "text", "选项 " + id)).toList();
        var body = new HashMap<String, Object>();
        body.put("type", type);
        body.put("stem", "请选择正确项");
        body.put("options", options);
        body.put("correctOptionIds", correct);
        body.put("explanation", "因为因此");
        body.put("knowledgePointId", knowledge);
        return data(write(HttpMethod.POST, "/questions", owner, body, UUID.randomUUID()).andExpect(status().isCreated()));
    }

    protected JsonNode questionWithKnowledge(SessionUser owner, String type, List<String> optionIds, List<String> correct,
                                             String knowledgePointId) throws Exception {
        var options = optionIds.stream().map(id -> (Object) Map.of("optionId", id, "text", "选项 " + id)).toList();
        var body = new HashMap<String, Object>();
        body.put("type", type);
        body.put("stem", "请选择正确项");
        body.put("options", options);
        body.put("correctOptionIds", correct);
        body.put("explanation", "因为因此");
        body.put("knowledgePointId", knowledgePointId);
        return data(write(HttpMethod.POST, "/questions", owner, body, UUID.randomUUID()).andExpect(status().isCreated()));
    }

    /** 创建并开始课堂，返回 roomId。 */
    protected String startedRoom(int capacity) throws Exception {
        var room = createRoom(capacity);
        String roomId = room.get("roomId").asText();
        write(HttpMethod.POST, "/rooms/" + roomId + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
                .andExpect(status().isOk());
        return roomId;
    }

    protected JsonNode draftRound(String roomId, String questionId, int durationSeconds, boolean shuffle) throws Exception {
        var body = new HashMap<String, Object>();
        body.put("questionId", questionId);
        body.put("questionVersion", 1);
        body.put("durationSeconds", durationSeconds);
        body.put("shuffleOptions", shuffle);
        body.put("sourceRoundId", null);
        return data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher, body, UUID.randomUUID())
                .andExpect(status().isCreated()));
    }

    protected JsonNode openRound(String roomId, String roundId) throws Exception {
        return data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/open", teacher,
                Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isOk()));
    }

    /** 建题 + 建轮次 + 发题的一步到位版本，返回 [roomId, roundId, questionId]。 */
    protected String[] openedSingleChoiceRound(List<SessionUser> students, int durationSeconds) throws Exception {
        String roomId = startedRoom(students.size() + 5);
        for (SessionUser student : students) member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        var round = draftRound(roomId, question.get("questionId").asText(), durationSeconds, true);
        openRound(roomId, round.get("roundId").asText());
        return new String[]{roomId, round.get("roundId").asText(), question.get("questionId").asText()};
    }

    protected JsonNode submit(String roomId, String roundId, SessionUser student, List<String> options, UUID key)
            throws Exception {
        return data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + roundId + "/answers", student,
                Map.of("selectedOptionIds", options), key));
    }

    /** 读取错误信封中的业务错误码，用于断言具体拒绝原因。 */
    protected String errorCode(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsByteArray()).get("code").asText();
    }

    protected int eventCount(String roomId, String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM room_event WHERE room_id=? AND event_type=?",
                Integer.class, roomId, type);
    }

    protected String roundState(String roundId) {
        return jdbc.queryForObject("SELECT state FROM question_round WHERE round_id=?", String.class, roundId);
    }

}

