package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.classroom.classroom.RoomSnapshotService;
import edu.classroom.identity.SessionUser;
import edu.classroom.replay.ReplaySnapshotService;
import edu.classroom.replay.RoomStateProjector;
import edu.classroom.replay.RoomStateService;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * 真实课堂链路自测：知识点用 G 的 API-06、题目/轮次/作答用 B 的真实 HTTP 接口、
 * 举手/点名/文字用 D 的真实 HTTP 接口写入，再用 G 的重放与诊断读取同一批事件。
 * 对应 2026-12-18 清单 G1（师生回放对照）与 G2（二测配对、诊断样本）。
 */
class ReplayRealClassroomIT extends RoundsTestSupport {
    @Autowired ReplaySnapshotService snapshotGenerator;
    @Autowired RoomStateService stateService;
    @Autowired RoomStateProjector projector;
    @Autowired RoomSnapshotService liveSnapshots;

    @Test
    void replaysAndDiagnosesARealClassroomRound() throws Exception {
        String roomId = startedRoom(10);
        var students = new ArrayList<SessionUser>();
        for (int index = 0; index < 5; index++) {
            var user = user("STUDENT");
            member(roomId, user, "JOINED");
            students.add(user);
        }
        var knowledge = data(write(HttpMethod.POST, "/knowledge-points", teacher,
            Map.of("name", "真实课堂-" + UUID.randomUUID(), "description", "回放自测"), UUID.randomUUID())
            .andExpect(status().isCreated()));
        String knowledgePointId = knowledge.get("knowledgePointId").asText();

        var question = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"), knowledgePointId);
        String sourceRound = draftRound(roomId, question.get("questionId").asText(), 60, true).get("roundId").asText();
        openRound(roomId, sourceRound);
        long openedSeq = seq(roomId);

        // 5 人作答：3 人正确，2 人错误。
        submit(roomId, sourceRound, students.get(0), List.of("opt_a"), UUID.randomUUID());
        submit(roomId, sourceRound, students.get(1), List.of("opt_a"), UUID.randomUUID());
        submit(roomId, sourceRound, students.get(2), List.of("opt_a"), UUID.randomUUID());
        submit(roomId, sourceRound, students.get(3), List.of("opt_b"), UUID.randomUUID());
        submit(roomId, sourceRound, students.get(4), List.of("opt_b"), UUID.randomUUID());
        long answeredSeq = seq(roomId);

        // D 的真实接口：举手、点名、接受、文字。
        var hand = data(write(HttpMethod.POST, "/rooms/" + roomId + "/hands", students.get(4), null, UUID.randomUUID())
            .andExpect(status().isCreated()));
        String handId = hand.get("handId").asText();
        long handSeq = seq(roomId);
        var inviteBody = mapper.createObjectNode().put("studentId", students.get(4).userId()).put("handId", handId);
        var call = data(write(HttpMethod.POST, "/rooms/" + roomId + "/calls", teacher, inviteBody, UUID.randomUUID())
            .andExpect(status().isCreated()));
        String callId = call.get("callId").asText();
        long invitedSeq = seq(roomId);
        write(HttpMethod.PATCH, "/rooms/" + roomId + "/calls/" + callId, students.get(4),
            Map.of("action", "ACCEPT", "expectedVersion", call.get("version").asInt()), UUID.randomUUID())
            .andExpect(status().isOk());
        write(HttpMethod.POST, "/rooms/" + roomId + "/calls/" + callId + "/messages", teacher,
            Map.of("text", "请说说你的思路"), UUID.randomUUID()).andExpect(status().isCreated());
        long textSeq = seq(roomId);
        assertThat(snapshotGenerator.generate(UUID.fromString(roomId))).isTrue();

        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + sourceRound + "/close", teacher,
            Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk());
        long closedSeq = seq(roomId);
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + sourceRound + "/reveal", teacher,
            Map.of("expectedVersion", 3), UUID.randomUUID()).andExpect(status().isOk());
        long revealedSeq = seq(roomId);
        assertThat(snapshotGenerator.generate(UUID.fromString(roomId))).isTrue();

        // 原轮次公布后，检查回放：两条重建路径与师生视图。
        for (long checkpoint : List.of(openedSeq, answeredSeq, handSeq, invitedSeq, textSeq, closedSeq, revealedSeq)) {
            var fromInitial = stateService.replayFromInitial(UUID.fromString(roomId), checkpoint);
            var fromSnapshot = stateService.stateAt(UUID.fromString(roomId), checkpoint);
            for (var viewer : List.of(teacher, students.get(0), students.get(4))) {
                var left = projector.project(fromInitial, viewer, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
                var right = projector.project(fromSnapshot, viewer, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
                assertThat(strip(mapper.valueToTree(left)))
                    .as("序号 %d / %s 的两种重建方式不一致", checkpoint, viewer.userId())
                    .isEqualTo(strip(mapper.valueToTree(right)));
            }
        }
        assertThat(teacherAt(roomId, invitedSeq).hands()).isEmpty();
        assertThat(teacherAt(roomId, invitedSeq).activeCall().state()).isEqualTo("INVITED");
        assertThat(teacherAt(roomId, textSeq).recentMessages()).extracting(message -> message.text())
            .containsExactly("请说说你的思路");
        assertThat(teacherAt(roomId, closedSeq).activeRound().solution()).isNotNull();
        var studentAtClosed = studentAt(roomId, closedSeq, students.get(0));
        assertThat(studentAtClosed.activeRound().solution()).isNull();
        assertThat(studentAtClosed.myAnswer().isCorrect()).isNull();
        var studentAtRevealed = studentAt(roomId, revealedSeq, students.get(0));
        assertThat(studentAtRevealed.activeRound().solution().correctOptionIds()).containsExactly("opt_a");
        assertThat(studentAtRevealed.myAnswer().isCorrect()).isTrue();
        assertThat(strip(mapper.valueToTree(studentAtRevealed)))
            .isEqualTo(strip(mapper.valueToTree(liveSnapshots.read(UUID.fromString(roomId), students.get(0)))));

        // 第 6 人在开题后通过 A 的真实加入接口进入课堂。
        String joinCode = jdbc.queryForObject("SELECT join_code FROM classroom WHERE room_id=?", String.class, roomId);
        var late = user("STUDENT");
        write(HttpMethod.POST, "/memberships", late, Map.of("joinCode", joinCode), UUID.randomUUID())
            .andExpect(status().isOk());

        // 二测：同知识点新题，6 人作答；共同样本 5 人，60% → 80%，+20 个百分点。
        var retestQuestion = questionWithKnowledge(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"), knowledgePointId);
        var retestBody = new HashMap<String, Object>();
        retestBody.put("questionId", retestQuestion.get("questionId").asText());
        retestBody.put("questionVersion", 1);
        retestBody.put("durationSeconds", 60);
        retestBody.put("shuffleOptions", true);
        retestBody.put("sourceRoundId", sourceRound);
        String retestRound = data(write(HttpMethod.POST, "/rooms/" + roomId + "/rounds", teacher, retestBody, UUID.randomUUID())
            .andExpect(status().isCreated())).get("roundId").asText();
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + retestRound + "/open", teacher,
            Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isOk());
        submit(roomId, retestRound, students.get(0), List.of("opt_a"), UUID.randomUUID());
        submit(roomId, retestRound, students.get(1), List.of("opt_a"), UUID.randomUUID());
        submit(roomId, retestRound, students.get(2), List.of("opt_a"), UUID.randomUUID());
        submit(roomId, retestRound, students.get(3), List.of("opt_a"), UUID.randomUUID());
        submit(roomId, retestRound, students.get(4), List.of("opt_b"), UUID.randomUUID());
        submit(roomId, retestRound, late, List.of("opt_a"), UUID.randomUUID());
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + retestRound + "/close", teacher,
            Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk());
        write(HttpMethod.POST, "/rooms/" + roomId + "/rounds/" + retestRound + "/reveal", teacher,
            Map.of("expectedVersion", 3), UUID.randomUUID()).andExpect(status().isOk());

        mvc.perform(get("/api/v1/rooms/" + roomId + "/rounds/" + retestRound + "/comparison").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.matchedCount").value(5))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.beforeRate").value(0.6))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.afterRate").value(0.8))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.changePercentagePoints").value(20.0));

        mvc.perform(get("/api/v1/rooms/" + roomId + "/diagnostics").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items.length()").value(1))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].roundCount").value(2))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].responseCount").value(11))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].correctCount").value(8))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].participantCount").value(6))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.items[0].status").value("CONSOLIDATE"));
    }

    private RoomSnapshotService.Snapshot teacherAt(String roomId, long atSeq) {
        var state = stateService.stateAt(UUID.fromString(roomId), atSeq);
        return projector.project(state, teacher, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
    }

    private RoomSnapshotService.Snapshot studentAt(String roomId, long atSeq, SessionUser student) {
        var state = stateService.stateAt(UUID.fromString(roomId), atSeq);
        return projector.project(state, student, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
    }

    private JsonNode strip(JsonNode node) {
        if (node.isObject()) {
            ((ObjectNode) node).remove("generatedAt");
            node.forEach(this::strip);
        } else if (node.isArray()) {
            node.forEach(this::strip);
        }
        return node;
    }
}
