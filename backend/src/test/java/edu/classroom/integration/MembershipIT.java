package edu.classroom.integration;

import edu.classroom.classroom.*;
import edu.classroom.shared.api.*;
import edu.classroom.shared.transaction.ClassroomWriter;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MembershipIT extends ClassroomIntegrationSupport {
    @Autowired MembershipService members;
    @MockitoSpyBean ClassroomWriter writer;
    @MockitoSpyBean IdempotencyExecutor idempotency;

    @Test void duplicateJoinDoesNotConsumeCapacityOrAppendAnotherEvent() throws Exception {
        var room = createRoom(1); String id = room.get("roomId").asText(); var input = Map.of("joinCode", room.get("joinCode").asText());
        var key = UUID.randomUUID();
        var first = data(write(POST, "/memberships", student, input, key).andExpect(status().isOk()).andExpect(jsonPath("$.data.room.joinCode").isEmpty()));
        write(POST, "/memberships", student, input, key).andExpect(status().isOk()).andExpect(header().string("X-Idempotent-Replay", "true"));
        var again = data(write(POST, "/memberships", student, input, UUID.randomUUID()).andExpect(status().isOk()));
        assertThat(again.at("/member/joinedAt")).isEqualTo(first.at("/member/joinedAt"));
        write(POST, "/memberships", otherStudent, input, UUID.randomUUID()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROOM_FULL"));
        assertThat(seq(id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT version FROM classroom WHERE room_id=?", Integer.class, id)).isEqualTo(1);
    }

    @Test void concurrentJoinsDoNotExceedCapacity() throws Exception {
        var room = createRoom(3); String id = room.get("roomId").asText();
        var input = new RoomModels.Join(room.get("joinCode").asText());
        var pool = Executors.newFixedThreadPool(8);
        try {
            var tasks = new ArrayList<Callable<String>>();
            for (int n = 0; n < 24; n++) {
                var applicant = user("STUDENT");
                tasks.add(() -> { try { members.join(applicant, UUID.randomUUID(), input); return "OK"; }
                    catch (BusinessException e) { return e.code().name(); } });
            }
            var outcomes = new ArrayList<String>(); for (var f : pool.invokeAll(tasks)) outcomes.add(f.get());
            assertThat(Collections.frequency(outcomes, "OK")).isEqualTo(3);
            assertThat(Collections.frequency(outcomes, "ROOM_FULL")).isEqualTo(21);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM membership WHERE room_id=? AND state='JOINED'", Integer.class, id)).isEqualTo(3);
            assertThat(seq(id)).isEqualTo(3);
        } finally { pool.shutdownNow(); }
    }

    @Test void leaveCleansInteractionsAndRejoinKeepsFirstJoinedTime() throws Exception {
        var room = createRoom(2); String id = room.get("roomId").asText(); var input = Map.of("joinCode", room.get("joinCode").asText());
        var first = data(write(POST, "/memberships", student, input, UUID.randomUUID()).andExpect(status().isOk()));
        String waiting = hand(id, "WAITING", 2), selected = hand(id, "SELECTED", 1), call = call(id, selected);
        var key = UUID.randomUUID();
        write(POST, "/rooms/" + id + "/leave", student, null, key).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT state FROM hand_raise WHERE hand_id=?", String.class, waiting)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT state FROM hand_raise WHERE hand_id=?", String.class, selected)).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT state FROM voice_call WHERE call_id=?", String.class, call)).isEqualTo("ENDED");
        assertThat(jdbc.queryForList("SELECT event_type FROM room_event WHERE room_id=? ORDER BY room_seq", String.class, id))
            .containsExactly("MEMBER_JOINED", "HAND_CANCELLED", "CALL_CHANGED", "MEMBER_LEFT");
        write(POST, "/rooms/" + id + "/leave", student, null, key).andExpect(status().isOk()).andExpect(header().string("X-Idempotent-Replay", "true"));
        write(POST, "/rooms/" + id + "/leave", student, null, UUID.randomUUID()).andExpect(status().isOk());
        assertThat(seq(id)).isEqualTo(4);
        mvc.perform(get("/api/v1/rooms/" + id).with(as(student))).andExpect(status().isForbidden());
        var rejoined = data(write(POST, "/memberships", student, input, UUID.randomUUID()).andExpect(status().isOk()));
        assertThat(rejoined.at("/member/joinedAt")).isEqualTo(first.at("/member/joinedAt"));
        assertThat(seq(id)).isEqualTo(5);
    }

    @Test void kickRevokesCachedJoinBeforeReplayAndAllowsLeftTargets() throws Exception {
        var room = createRoom(2); String id = room.get("roomId").asText(); var input = Map.of("joinCode", room.get("joinCode").asText());
        var joinKey = UUID.randomUUID();
        write(POST, "/memberships", student, input, joinKey).andExpect(status().isOk());
        write(POST, "/rooms/" + id + "/leave", student, null, UUID.randomUUID()).andExpect(status().isOk());
        var key = UUID.randomUUID(); String path = "/rooms/" + id + "/members/" + student.userId() + "/kick";
        write(POST, path, teacher, Map.of("reason", "错误课堂"), key).andExpect(status().isOk());
        write(POST, path, teacher, Map.of("reason", "错误课堂"), key).andExpect(status().isOk()).andExpect(header().string("X-Idempotent-Replay", "true"));
        for (var retry : List.of(joinKey, UUID.randomUUID())) write(POST, "/memberships", student, input, retry)
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MEMBER_KICKED"));
        mvc.perform(get("/api/v1/rooms").with(as(student))).andExpect(jsonPath("$.data.items.length()").value(0));
        write(POST, path, otherTeacher, Map.of("reason", "越权"), key).andExpect(status().isForbidden());
    }

    @Test void reusedJoinCodeDoesNotChangeAnOldIdempotentRequestsTarget() throws Exception {
        var old = createRoom(2); String id = old.get("roomId").asText(); var input = Map.of("joinCode", old.get("joinCode").asText());
        var key = UUID.randomUUID(); write(POST, "/memberships", student, input, key).andExpect(status().isOk());
        jdbc.update("UPDATE classroom SET state='ENDED' WHERE room_id=?", id);
        var newer = createRoom(2);
        jdbc.update("UPDATE classroom SET join_code=? WHERE room_id=?", old.get("joinCode").asText(), newer.get("roomId").asText());
        write(POST, "/memberships", student, input, key).andExpect(status().isOk()).andExpect(jsonPath("$.data.room.roomId").value(id));
        write(POST, "/rooms/" + id + "/members/" + student.userId() + "/kick", teacher, Map.of("reason", "撤销原权限"), UUID.randomUUID()).andExpect(status().isOk());
        write(POST, "/memberships", student, input, key).andExpect(status().isForbidden());
        write(POST, "/memberships", student, input, UUID.randomUUID()).andExpect(status().isOk()).andExpect(jsonPath("$.data.room.roomId").value(newer.get("roomId").asText()));
    }

    @Test void membershipIsRecheckedAfterWaitingForClassroomLock() throws Exception {
        var room = createRoom(2); UUID id = UUID.fromString(room.get("roomId").asText());
        var key = UUID.randomUUID(); var input = new RoomModels.Join(room.get("joinCode").asText());
        members.join(student, key, input);
        var startedLock = new CountDownLatch(1);
        ClassroomWriter target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(writer);
        doAnswer(invocation -> { startedLock.countDown(); return invocation.callRealMethod(); }).when(target).lock(id);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var pending = new TransactionTemplate(transactions).execute(status -> {
                jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=? FOR UPDATE", Long.class, id.toString());
                jdbc.update("UPDATE membership SET state='KICKED' WHERE room_id=? AND user_id=?", id.toString(), student.userId());
                var result = pool.submit(() -> members.join(student, key, input));
                try { assertThat(startedLock.await(5, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException e) { throw new IllegalStateException(e); }
                return result;
            });
            assertThatThrownBy(() -> pending.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException)error.getCause()).code()).isEqualTo(ErrorCode.MEMBER_KICKED));
        } finally { pool.shutdownNow(); }
    }

    @Test void membersAreTeacherOnlyAndPresenceDoesNotRestoreLeftQualification() throws Exception {
        String id = createRoom(3).get("roomId").asText(); member(id, student, "JOINED"); member(id, otherStudent, "LEFT");
        jdbc.update("UPDATE membership SET joined_at='2026-01-01 00:00:00.000' WHERE room_id=?", id);
        when(presence.online(eq(UUID.fromString(id)), anyList(), any(Instant.class))).thenReturn(Map.of(student.userId(), true, otherStudent.userId(), true));
        var page = data(mvc.perform(get("/api/v1/rooms/" + id + "/members").param("limit", "1").with(as(teacher))).andExpect(status().isOk()));
        var second = data(mvc.perform(get("/api/v1/rooms/" + id + "/members").param("limit", "1").param("cursor", page.get("nextCursor").asText()).with(as(teacher))).andExpect(status().isOk()));
        assertThat(second.get("nextCursor").isNull()).isTrue();
        var items = List.of(page.get("items").get(0), second.get("items").get(0));
        for (var item : items) assertThat(item.get("online").asBoolean()).isEqualTo(item.get("membershipState").asText().equals("JOINED"));
        mvc.perform(get("/api/v1/rooms/" + id + "/members").with(as(student))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/rooms/" + id + "/members").with(as(otherTeacher))).andExpect(status().isForbidden());
        write(POST, "/memberships", teacher, Map.of("joinCode", "123456"), UUID.randomUUID()).andExpect(status().isForbidden());
        write(POST, "/memberships", student, Map.of("joinCode", "12345"), UUID.randomUUID()).andExpect(status().isBadRequest());
    }

    private String hand(String roomId, String state, long seq) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO hand_raise(hand_id,room_id,user_id,state,queue_seq,raised_at) VALUES(?,?,?,?,?,CURRENT_TIMESTAMP(3))", id, roomId, student.userId(), state, seq);
        return id;
    }

    @Test void replayDiscoveredAfterCodeResolutionStillChecksTheOriginalMembership() throws Exception {
        var old = createRoom(2); String oldId = old.get("roomId").asText();
        var input = new RoomModels.Join(old.get("joinCode").asText()); var key = UUID.randomUUID();
        var lookupFinished = new CountDownLatch(1); var resume = new CountDownLatch(1);
        IdempotencyExecutor target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(idempotency);
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            if (Thread.currentThread().getName().equals("delayed-join")) {
                lookupFinished.countDown(); assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return result;
        }).when(target).findCompleted(UUID.fromString(student.userId()), "POST", "/api/v1/memberships", key);
        var pool = Executors.newSingleThreadExecutor(action -> new Thread(action, "delayed-join"));
        try {
            var pending = pool.submit(() -> members.join(student, key, input));
            assertThat(lookupFinished.await(5, TimeUnit.SECONDS)).isTrue();
            members.join(student, key, input);
            members.kick(UUID.fromString(oldId), UUID.fromString(student.userId()), teacher, UUID.randomUUID(), new RoomModels.Kick("撤销"));
            jdbc.update("UPDATE classroom SET state='ENDED' WHERE room_id=?", oldId);
            String newId = createRoom(2).get("roomId").asText();
            jdbc.update("UPDATE classroom SET join_code=? WHERE room_id=?", input.joinCode(), newId);
            resume.countDown();
            assertThatThrownBy(() -> pending.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException)error.getCause()).code()).isEqualTo(ErrorCode.MEMBER_KICKED));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM membership WHERE room_id=?", Integer.class, newId)).isZero();
        } finally { resume.countDown(); pool.shutdownNow(); }
    }
    private String call(String roomId, String handId) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO voice_call(call_id,room_id,teacher_id,student_id,hand_id,state,expires_at) VALUES(?,?,?,?,?,'ACTIVE',CURRENT_TIMESTAMP(3))", id, roomId, teacher.userId(), student.userId(), handId);
        return id;
    }
}
