package edu.classroom.integration;

import edu.classroom.classroom.RoomModels;
import edu.classroom.shared.api.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.http.HttpMethod.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RoomManagementIT extends ClassroomIntegrationSupport {
    @Test void creationReplayAndImmutableInitialSnapshot() throws Exception {
        var key = UUID.randomUUID();
        var input = Map.of("title", "初始标题", "capacity", 3);
        var first = write(POST, "/rooms", teacher, input, key).andExpect(status().isCreated()).andReturn();
        var room = mapper.readTree(first.getResponse().getContentAsByteArray()).get("data");
        String id = room.get("roomId").asText();
        assertThat(room.get("joinCode").asText()).matches("[0-9]{6}");
        var replay = write(POST, "/rooms", teacher, input, key).andExpect(status().isOk())
            .andExpect(header().string("X-Idempotent-Replay", "true")).andReturn();
        assertThat(mapper.readTree(replay.getResponse().getContentAsByteArray()).get("data")).isEqualTo(room);
        assertThat(mapper.readTree(replay.getResponse().getContentAsByteArray()).get("requestId"))
            .isNotEqualTo(mapper.readTree(first.getResponse().getContentAsByteArray()).get("requestId"));
        write(PATCH, "/rooms/" + id, teacher, Map.of("expectedVersion", 1, "title", "修改标题", "capacity", 4), UUID.randomUUID())
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(2));
        var initial = mapper.readTree(jdbc.queryForObject("SELECT state_json FROM room_snapshot WHERE room_id=? AND through_seq=0", String.class, id));
        assertThat(initial.at("/room/title").asText()).isEqualTo("初始标题");
        assertThat(initial.at("/room/version").asInt()).isEqualTo(1);
        assertThat(initial.get("throughSeq").asText()).isEqualTo("0");
        assertThat(events(id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox o JOIN room_event e ON o.event_id=e.event_id WHERE e.room_id=?", Integer.class, id)).isEqualTo(1);
    }

    @Test void sameKeyCannotBeReusedForDifferentCreationInput() throws Exception {
        var key = UUID.randomUUID();
        write(POST, "/rooms", teacher, Map.of("title", "一", "capacity", 1), key).andExpect(status().isCreated());
        write(POST, "/rooms", teacher, Map.of("title", "二", "capacity", 1), key)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test void ownershipAndStudentViewsAreEnforced() throws Exception {
        var room = createRoom(3); String id = room.get("roomId").asText();
        member(id, student, "JOINED"); member(id, otherStudent, "KICKED");
        mvc.perform(get("/api/v1/rooms/" + id).with(as(student))).andExpect(status().isOk()).andExpect(jsonPath("$.data.joinCode").isEmpty());
        mvc.perform(get("/api/v1/rooms/" + id).with(as(otherStudent))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/rooms/" + id).with(as(otherTeacher))).andExpect(status().isForbidden());
        write(POST, "/rooms", student, Map.of("title", "不允许", "capacity", 1), UUID.randomUUID()).andExpect(status().isForbidden());
        write(PATCH, "/rooms/" + id, otherTeacher, Map.of("expectedVersion", 1, "title", "越权", "capacity", 3), UUID.randomUUID()).andExpect(status().isForbidden());
    }

    @Test void keysetPaginationHandlesEqualTimestampsAndMembershipVisibility() throws Exception {
        var ids = new ArrayList<String>();
        for (int n = 0; n < 3; n++) ids.add(createRoom(3).get("roomId").asText());
        jdbc.update("UPDATE classroom SET created_at='2026-01-01 00:00:00.000' WHERE owner_id=?", teacher.userId());
        var seen = new ArrayList<String>(); String cursor = null;
        do {
            var request = get("/api/v1/rooms").param("limit", "1").with(as(teacher));
            if (cursor != null) request.param("cursor", cursor);
            var page = data(mvc.perform(request).andExpect(status().isOk()));
            page.get("items").forEach(r -> seen.add(r.get("roomId").asText()));
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asText();
        } while (cursor != null);
        assertThat(seen).containsExactlyElementsOf(ids.stream().sorted(Comparator.reverseOrder()).toList());
        member(ids.get(0), student, "JOINED"); member(ids.get(1), student, "LEFT"); member(ids.get(2), student, "KICKED");
        mvc.perform(get("/api/v1/rooms").with(as(student))).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items.length()").value(2)).andExpect(jsonPath("$.data.items[0].joinCode").isEmpty());
        mvc.perform(get("/api/v1/rooms").param("state", "RUNNING").with(as(teacher)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(0));
    }

    @Test void invalidHeadersPathsQueriesAndBodyReturn400() throws Exception {
        write(POST, "/rooms", teacher, Map.of("title", "有效标题", "capacity", 1), null)
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        write(POST, "/rooms", teacher, Map.of("title", "有效标题", "capacity", 1.5), UUID.randomUUID()).andExpect(status().isBadRequest());
        write(POST, "/rooms", teacher, Map.of("title", "有效标题", "capacity", 201), UUID.randomUUID()).andExpect(status().isBadRequest());
        write(POST, "/rooms", teacher, Map.of("title", "有效标题", "capacity", 1, "ownerId", otherTeacher.userId()), UUID.randomUUID()).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/rooms/1-1-1-1-1").with(as(teacher))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/rooms").param("limit", "101").with(as(teacher))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/rooms").param("limit", "oops").with(as(teacher))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/rooms").param("state", "UNKNOWN").with(as(teacher))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/rooms").param("cursor", "!").with(as(teacher))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/rooms")).andExpect(status().isUnauthorized());
    }

    @Test void capacityAndVersionAreCheckedAfterIdempotentReplay() throws Exception {
        var room = createRoom(3); String id = room.get("roomId").asText();
        member(id, student, "JOINED"); member(id, otherStudent, "JOINED");
        write(PATCH, "/rooms/" + id, teacher, Map.of("expectedVersion", 1, "title", "缩容", "capacity", 1), UUID.randomUUID())
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROOM_STATE_INVALID"));
        var key = UUID.randomUUID(); var input = Map.of("expectedVersion", 1, "title", "更新", "capacity", 2);
        write(PATCH, "/rooms/" + id, teacher, input, key).andExpect(status().isOk());
        write(PATCH, "/rooms/" + id, teacher, input, key).andExpect(status().isOk()).andExpect(header().string("X-Idempotent-Replay", "true"));
        write(PATCH, "/rooms/" + id, teacher, input, UUID.randomUUID()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        assertThat(seq(id)).isEqualTo(1);
    }

    @Test void concurrentCreationWithSameKeyCreatesOneRoom() throws Exception {
        var pool = Executors.newFixedThreadPool(6); var key = UUID.randomUUID();
        try {
            var calls = new ArrayList<Callable<String>>();
            for (int n = 0; n < 18; n++) calls.add(() -> rooms.create(teacher, key, new RoomModels.Create("并发创建", 1)).data().get("roomId").asText());
            var ids = new HashSet<String>(); for (var result : pool.invokeAll(calls)) ids.add(result.get());
            assertThat(ids).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM classroom WHERE owner_id=?", Integer.class, teacher.userId())).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }

    @Test void failedOuterTransactionRollsBackBusinessEventAndIdempotency() throws Exception {
        String id = createRoom(3).get("roomId").asText(); var key = UUID.randomUUID();
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> {
            rooms.update(UUID.fromString(id), teacher, key, new RoomModels.Update(1, "应回滚", 3));
            throw new IllegalStateException("abort transaction");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT title FROM classroom WHERE room_id=?", String.class, id)).isEqualTo("原始课堂");
        assertThat(seq(id)).isZero(); assertThat(events(id)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_record WHERE idempotency_key=?", Integer.class, key.toString())).isZero();
    }
}
