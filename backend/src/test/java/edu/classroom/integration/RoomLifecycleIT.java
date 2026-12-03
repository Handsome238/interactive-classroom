package edu.classroom.integration;

import edu.classroom.classroom.*;
import edu.classroom.shared.api.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.http.HttpMethod.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RoomLifecycleIT extends ClassroomIntegrationSupport {
    @Autowired RoomLifecycleService lifecycle;

    @Test void legalTransitionsVersionChecksAndRetries() throws Exception {
        String id = createRoom(3).get("roomId").asText();
        write(POST, "/rooms/" + id + "/end", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROOM_STATE_INVALID"));
        var startKey = UUID.randomUUID();
        write(POST, "/rooms/" + id + "/start", teacher, Map.of("expectedVersion", 1), startKey)
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("RUNNING")).andExpect(jsonPath("$.data.version").value(2));
        write(POST, "/rooms/" + id + "/start", teacher, Map.of("expectedVersion", 1), startKey).andExpect(status().isOk()).andExpect(header().string("X-Idempotent-Replay", "true"));
        write(POST, "/rooms/" + id + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        write(PATCH, "/rooms/" + id, teacher, Map.of("expectedVersion", 2, "title", "开课后修改", "capacity", 3), UUID.randomUUID()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROOM_STATE_INVALID"));
        var endKey = UUID.randomUUID();
        write(POST, "/rooms/" + id + "/end", teacher, Map.of("expectedVersion", 2), endKey).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("ENDED"))
            .andExpect(jsonPath("$.data.version").value(3)).andExpect(jsonPath("$.data.endedAt").isString());
        write(POST, "/rooms/" + id + "/end", teacher, Map.of("expectedVersion", 2), endKey).andExpect(status().isOk()).andExpect(header().string("X-Idempotent-Replay", "true"));
        write(POST, "/rooms/" + id + "/end", teacher, Map.of("expectedVersion", 3), UUID.randomUUID()).andExpect(status().isConflict());
        assertThat(seq(id)).isEqualTo(2);
    }

    @Test void endingClosesRoundAndInteractionsInEventOrderWithoutRevealingAnswers() throws Exception {
        var room = createRoom(3); String id = room.get("roomId").asText(); member(id, student, "JOINED"); member(id, otherStudent, "JOINED");
        lifecycle.start(UUID.fromString(id), teacher, UUID.randomUUID(), new RoomModels.Version(1));
        String round = ClassroomFixtures.round(jdbc, id, teacher, "OPEN", student, otherStudent);
        String selected = ClassroomFixtures.hand(jdbc, id, student, "SELECTED", 1);
        String waiting = ClassroomFixtures.hand(jdbc, id, otherStudent, "WAITING", 2);
        String call = ClassroomFixtures.call(jdbc, id, teacher, student, selected);
        jdbc.update("INSERT INTO answer(answer_id,room_id,round_id,user_id,selected_option_ids,is_correct,accepted_at,room_seq) VALUES(?,?,?,?,?,TRUE,CURRENT_TIMESTAMP(3),1)", UUID.randomUUID().toString(), id, round, student.userId(), "[\"a\"]");
        write(POST, "/rooms/" + id + "/end", teacher, Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT state FROM question_round WHERE round_id=?", String.class, round)).isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("SELECT revealed_at FROM question_round WHERE round_id=?", java.sql.Timestamp.class, round)).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer WHERE round_id=?", Integer.class, round)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM round_eligibility WHERE round_id=?", Integer.class, round)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT state FROM voice_call WHERE call_id=?", String.class, call)).isEqualTo("ENDED");
        assertThat(jdbc.queryForObject("SELECT state FROM hand_raise WHERE hand_id=?", String.class, waiting)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT state FROM hand_raise WHERE hand_id=?", String.class, selected)).isEqualTo("DONE");
        assertThat(jdbc.queryForList("SELECT event_type FROM room_event WHERE room_id=? ORDER BY room_seq", String.class, id))
            .containsExactly("ROOM_STARTED", "ROUND_OPENED", "ROUND_CLOSED", "HAND_CANCELLED", "CALL_CHANGED", "ROOM_ENDED");
        write(POST, "/memberships", user("STUDENT"), Map.of("joinCode", room.get("joinCode").asText()), UUID.randomUUID())
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROOM_ENDED"));
    }

    @Test void cleanupRollsBackTogetherWhenTheTransactionFails() throws Exception {
        String id = createRoom(2).get("roomId").asText(); member(id, student, "JOINED");
        lifecycle.start(UUID.fromString(id), teacher, UUID.randomUUID(), new RoomModels.Version(1));
        String round = ClassroomFixtures.round(jdbc, id, teacher, "OPEN", student);
        String hand = ClassroomFixtures.hand(jdbc, id, student, "WAITING", 2); var key = UUID.randomUUID();
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> {
            lifecycle.end(UUID.fromString(id), teacher, key, new RoomModels.Version(2)); throw new IllegalStateException("rollback all");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT state FROM classroom WHERE room_id=?", String.class, id)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT state FROM question_round WHERE round_id=?", String.class, round)).isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("SELECT state FROM hand_raise WHERE hand_id=?", String.class, hand)).isEqualTo("WAITING");
        assertThat(seq(id)).isEqualTo(2); assertThat(events(id)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_record WHERE idempotency_key=?", Integer.class, key.toString())).isZero();
    }

    @Test void concurrentEndRequestsOnlyCloseOnce() throws Exception {
        UUID id = UUID.fromString(createRoom(2).get("roomId").asText());
        lifecycle.start(id, teacher, UUID.randomUUID(), new RoomModels.Version(1));
        var pool = Executors.newFixedThreadPool(6);
        try {
            var tasks = new ArrayList<Callable<String>>();
            for (int n = 0; n < 12; n++) tasks.add(() -> {
                try { lifecycle.end(id, teacher, UUID.randomUUID(), new RoomModels.Version(2)); return "OK"; }
                catch (BusinessException e) { return e.code().name(); }
            });
            var results = new ArrayList<String>(); for (var future : pool.invokeAll(tasks)) results.add(future.get());
            assertThat(Collections.frequency(results, "OK")).isEqualTo(1);
            assertThat(Collections.frequency(results, "VERSION_CONFLICT")).isEqualTo(11);
            assertThat(seq(id.toString())).isEqualTo(2);
        } finally { pool.shutdownNow(); }
    }
}
