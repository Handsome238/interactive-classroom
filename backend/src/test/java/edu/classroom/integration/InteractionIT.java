package edu.classroom.integration;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.SessionUser;
import edu.classroom.interaction.application.CallTransitions;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.DELETE;
import static org.springframework.http.HttpMethod.PATCH;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = {
    "app.rtc.turn-urls=turn:example.invalid:3478?transport=udp",
    "app.rtc.turn-secret=integration-test-shared-secret"
})
class InteractionIT extends ClassroomIntegrationSupport {
    @Autowired CallTransitions transitions;

    @Test
    void enqueuesOnceAndOnlyTheTeacherSeesBothStudents() throws Exception {
        String room = runningRoom();
        String handsPath = "/rooms/" + room + "/hands";
        UUID key = UUID.randomUUID();
        JsonNode first = data(write(POST, handsPath, student, null, key).andExpect(status().isCreated()));
        JsonNode repeated = data(write(POST, handsPath, student, null, key).andExpect(status().isOk())
            .andExpect(header().string("X-Idempotent-Replay", "true")));
        assertThat(repeated).isEqualTo(first);

        JsonNode second = data(write(POST, handsPath, otherStudent, null, UUID.randomUUID()).andExpect(status().isCreated()));
        assertThat(Long.parseLong(second.path("queueSeq").asText())).isGreaterThan(Long.parseLong(first.path("queueSeq").asText()));
        read(handsPath, teacher).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].handId").value(first.path("handId").asText()))
            .andExpect(jsonPath("$.data.items[1].handId").value(second.path("handId").asText()));
        read(handsPath, student).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1));
        write(DELETE, handsPath + "/me", student, null, UUID.randomUUID()).andExpect(status().isOk());
        read(handsPath, student).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(0));
    }

    @Test
    void directInvitationSelectsOnlyTheNamedStudentsHandAndAllowsRaisingAgain() throws Exception {
        String room = runningRoom();
        String path = "/rooms/" + room;
        String hands = path + "/hands";
        String hand = data(write(POST, hands, student, null, UUID.randomUUID())).path("handId").asText();
        write(POST, hands, otherStudent, null, UUID.randomUUID()).andExpect(status().isCreated());
        JsonNode invited = invite(room, student, null);
        assertThat(invited.path("handId").asText()).isEqualTo(hand);
        read(path + "/snapshot", teacher).andExpect(jsonPath("$.data.hands.length()").value(1))
                .andExpect(jsonPath("$.data.hands[0].userId").value(otherStudent.userId()));
        write(POST, path + "/calls", teacher, mapper.createObjectNode().put("studentId", student.userId()).putNull("handId"),
                UUID.randomUUID()).andExpect(status().isOk()).andExpect(jsonPath("$.data.callId").value(invited.path("callId").asText()));
        write(PATCH, path + "/calls/" + invited.path("callId").asText(), student,
                Map.of("action", "DECLINE", "expectedVersion", invited.path("version").asInt()), UUID.randomUUID())
                .andExpect(status().isOk());
        read(hands, student).andExpect(jsonPath("$.data.items.length()").value(0));
        write(POST, hands, student, null, UUID.randomUUID()).andExpect(status().isCreated());
    }

    @Test
    void expiresAnUnansweredInvitationAndFreesItsQueueAndCallSlot() throws Exception {
        String room = runningRoom();
        String handsPath = "/rooms/" + room + "/hands";
        String hand = data(write(POST, handsPath, student, null, UUID.randomUUID()).andExpect(status().isCreated())).path("handId").asText();
        JsonNode invited = invite(room, student, hand);
        String call = invited.path("callId").asText();
        assertThat(jdbc.queryForObject("SELECT state FROM hand_raise WHERE hand_id=?", String.class, hand)).isEqualTo("SELECTED");
        moveDeadlineToPast(call);
        transitions.expireRoom(UUID.fromString(room));
        transitions.expireRoom(UUID.fromString(room));
        assertThat(jdbc.queryForObject("SELECT state FROM voice_call WHERE call_id=?", String.class, call)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT state FROM hand_raise WHERE hand_id=?", String.class, hand)).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT version FROM voice_call WHERE call_id=?", Integer.class, call)).isEqualTo(2);
        assertThat(invite(room, otherStudent, null).path("callId").asText()).isNotEqualTo(call);
    }

    @Test
    void concurrentAudioReportsConvergeToOneActiveCallAfterVersionRefresh() throws Exception {
        String room = runningRoom();
        String call = invite(room, student, null).path("callId").asText();
        String path = "/rooms/" + room + "/calls/" + call;
        write(PATCH, path, student, Map.of("action", "ACCEPT", "expectedVersion", 1), UUID.randomUUID())
                .andExpect(status().isOk());
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var reports = List.of(teacher, student).stream().map(actor -> pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                var response = write(PATCH, path, actor, Map.of("action", "CONNECTED", "expectedVersion", 2), UUID.randomUUID());
                if (response.andReturn().getResponse().getStatus() == 200) return 200;
                response.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
                var current = data(read("/rooms/" + room + "/calls/current", actor)).path("call");
                assertThat(current.path("callId").asText()).isEqualTo(call);
                write(PATCH, path, actor, Map.of("action", "CONNECTED", "expectedVersion", current.path("version").asInt()),
                        UUID.randomUUID()).andExpect(status().isOk());
                return 409;
            })).toList();
            assertThat(List.of(reports.get(0).get(10, TimeUnit.SECONDS), reports.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        read("/rooms/" + room + "/calls/current", teacher)
                .andExpect(jsonPath("$.data.call.state").value("ACTIVE"))
                .andExpect(jsonPath("$.data.call.version").value(4));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM room_event WHERE room_id=? AND event_type='CALL_CHANGED'
                  AND payload->>'$.call.state'='ACTIVE'
                """, Integer.class, room)).isOne();
    }

    @Test
    void switchesToTextOnDeadlineWithTheSameCallAndLimitsVisibility() throws Exception {
        String room = runningRoom();
        JsonNode invited = invite(room, student, null);
        String call = invited.path("callId").asText();
        String callPath = "/rooms/" + room + "/calls/" + call;
        String currentPath = "/rooms/" + room + "/calls/current";

        read(currentPath, otherStudent).andExpect(status().isOk()).andExpect(jsonPath("$.data.call").isEmpty());
        read(callPath + "/rtc-config", otherStudent).andExpect(status().isForbidden());
        read(callPath + "/rtc-config", student).andExpect(status().isConflict());
        var action = Map.of("action", "ACCEPT", "expectedVersion", invited.path("version").asInt());
        write(PATCH, callPath, teacher, action, UUID.randomUUID()).andExpect(status().isForbidden());
        write(PATCH, callPath, student, action, UUID.randomUUID()).andExpect(status().isOk());
        read(callPath + "/rtc-config", student).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.offererId").value(teacher.userId()));

        moveDeadlineToPast(call);
        transitions.expireRoom(UUID.fromString(room));
        read(currentPath, teacher).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.call.callId").value(call))
            .andExpect(jsonPath("$.data.call.state").value("ACTIVE"))
            .andExpect(jsonPath("$.data.call.mediaMode").value("TEXT"));
        read(callPath + "/rtc-config", student).andExpect(status().isConflict());

        String messages = callPath + "/messages";
        var message = Map.of("text", "继续用文字讨论");
        write(POST, messages, otherStudent, message, UUID.randomUUID()).andExpect(status().isForbidden());
        JsonNode sent = data(write(POST, messages, student, message, UUID.randomUUID()).andExpect(status().isCreated()));
        assertThat(jdbc.queryForObject("SELECT room_seq FROM call_message WHERE message_id=?", Long.class, sent.path("messageId").asText()))
            .isEqualTo(Long.parseLong(sent.path("roomSeq").asText()));
    }

    private String runningRoom() throws Exception {
        JsonNode created = createRoom(4);
        String room = created.path("roomId").asText();
        member(room, student, "JOINED");
        member(room, otherStudent, "JOINED");
        write(POST, "/rooms/" + room + "/start", teacher, Map.of("expectedVersion", created.path("version").asInt()), UUID.randomUUID())
            .andExpect(status().isOk());
        return room;
    }

    private JsonNode invite(String room, SessionUser recipient, String handId) throws Exception {
        var body = mapper.createObjectNode().put("studentId", recipient.userId()).put("handId", handId);
        return data(write(POST, "/rooms/" + room + "/calls", teacher, body, UUID.randomUUID()).andExpect(status().isCreated()));
    }

    private ResultActions read(String path, SessionUser user) throws Exception {
        return mvc.perform(get("/api/v1" + path).with(as(user)));
    }

    private void moveDeadlineToPast(String call) {
        jdbc.update("UPDATE voice_call SET expires_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(3)) WHERE call_id=?", call);
    }
}
