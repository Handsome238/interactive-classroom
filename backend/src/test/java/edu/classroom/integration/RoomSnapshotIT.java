package edu.classroom.integration;

import edu.classroom.classroom.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RoomSnapshotIT extends ClassroomIntegrationSupport {
    @Autowired RoomSnapshotService snapshots;
    @MockitoSpyBean RoomRepository repository;

    @Test void emptySnapshotAndAccessRulesFollowTheContract() throws Exception {
        String id = createRoom(3).get("roomId").asText(); member(id, student, "JOINED"); member(id, otherStudent, "LEFT");
        mvc.perform(get("/api/v1/rooms/" + id + "/snapshot").with(as(student))).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.throughSeq").value("0")).andExpect(jsonPath("$.data.room.joinCode").isEmpty())
            .andExpect(jsonPath("$.data.activeRound").isEmpty()).andExpect(jsonPath("$.data.hands.length()").value(0));
        mvc.perform(get("/api/v1/rooms/" + id + "/snapshot").with(as(otherStudent))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/rooms/" + id + "/snapshot").with(as(otherTeacher))).andExpect(status().isForbidden());
        jdbc.update("UPDATE membership SET state='KICKED' WHERE room_id=? AND user_id=?", id, student.userId());
        mvc.perform(get("/api/v1/rooms/" + id + "/snapshot").with(as(student))).andExpect(status().isForbidden());
    }

    @Test void answerVisibilityOptionOrderAndTeacherStatisticsAreProjected() throws Exception {
        String id = createRoom(3).get("roomId").asText(); UUID roomId = UUID.fromString(id);
        member(id, student, "JOINED"); member(id, otherStudent, "JOINED");
        String round = ClassroomFixtures.round(jdbc, id, teacher, "OPEN", student, otherStudent);
        answer(id, round, student.userId(), "[\"a\"]", true, 2);
        answer(id, round, otherStudent.userId(), "[\"b\"]", false, 3);
        jdbc.update("UPDATE classroom_writer SET last_seq=3 WHERE room_id=?", id);
        var teacherView = snapshots.read(roomId, teacher);
        assertThat(teacherView.statistics().submittedCount()).isEqualTo(2);
        assertThat(teacherView.statistics().correctCount()).isEqualTo(1);
        assertThat(teacherView.statistics().correctRate()).isEqualTo(0.5);
        assertThat(teacherView.statistics().participationRate()).isEqualTo(1.0);
        assertThat(teacherView.statistics().throughSeq()).isEqualTo(teacherView.throughSeq());
        assertThat(teacherView.myAnswer()).isNull(); assertThat(teacherView.activeRound().solution()).isNotNull();
        var studentView = snapshots.read(roomId, student);
        assertThat(studentView.statistics()).isNull(); assertThat(studentView.activeRound().solution()).isNull();
        assertThat(studentView.myAnswer().isCorrect()).isNull(); assertThat(studentView.myAnswer().selectedOptionIds()).containsExactly("a");
        assertThat(studentView.activeRound().options()).extracting("optionId").containsExactly("b", "a");
        var late = user("STUDENT"); member(id, late, "JOINED");
        assertThat(snapshots.read(roomId, late).activeRound().eligible()).isFalse();
        assertThat(snapshots.read(roomId, late).myAnswer()).isNull();
        // 输出可重用的契约样本，供 JSON Schema 检查，不包含账号凭证。
        Files.createDirectories(Path.of("target", "contract-samples"));
        mapper.writeValue(Path.of("target", "contract-samples", "snapshot-teacher.json").toFile(), teacherView);
        mapper.writeValue(Path.of("target", "contract-samples", "snapshot-student.json").toFile(), studentView);
        jdbc.update("UPDATE question_round SET state='REVEALED',version=version+1,revealed_at=CURRENT_TIMESTAMP(3) WHERE round_id=?", round);
        var revealed = snapshots.read(roomId, student);
        assertThat(revealed.activeRound().solution().correctOptionIds()).containsExactly("a");
        assertThat(revealed.myAnswer().isCorrect()).isTrue();
    }

    @Test void draftDoesNotReplaceTheLatestPublishedRoundAndEmptyRatesAreNull() throws Exception {
        String id = createRoom(2).get("roomId").asText();
        String published = ClassroomFixtures.round(jdbc, id, teacher, "CLOSED");
        String draft = ClassroomFixtures.round(jdbc, id, teacher, "DRAFT");
        jdbc.update("UPDATE question_round SET opened_at=NULL,deadline_at=NULL WHERE round_id=?", draft);
        var snapshot = snapshots.read(UUID.fromString(id), teacher);
        assertThat(snapshot.activeRound().roundId()).isEqualTo(published);
        assertThat(snapshot.statistics().correctRate()).isNull();
        assertThat(snapshot.statistics().participationRate()).isNull();
        assertThat(snapshot.statistics().submittedCount()).isZero();
        assertThat(snapshot.statistics().optionCounts()).allMatch(count -> count.count() == 0);
    }

    @Test void publicationSequenceDecidesTheLatestRoundWhenTimestampsTie() throws Exception {
        String id = createRoom(2).get("roomId").asText();
        UUID olderId = UUID.fromString("f" + UUID.randomUUID().toString().substring(1));
        UUID newerId = UUID.fromString("0" + UUID.randomUUID().toString().substring(1));
        String older = ClassroomFixtures.round(jdbc, id, teacher, "CLOSED", olderId);
        String newer = ClassroomFixtures.round(jdbc, id, teacher, "CLOSED", newerId);
        jdbc.update("UPDATE question_round SET opened_at='2026-12-03 02:00:00.000' WHERE room_id=?", id);
        assertThat(older).isGreaterThan(newer);
        var snapshot = snapshots.read(UUID.fromString(id), teacher);
        assertThat(snapshot.throughSeq()).isEqualTo("2");
        assertThat(snapshot.activeRound().roundId()).isEqualTo(newer);
        assertThat(snapshot.statistics().roundId()).isEqualTo(newer);
    }

    @Test void privateHandsCallsAndMessagesAreFilteredAndWindowIsStable() throws Exception {
        String id = createRoom(3).get("roomId").asText(); UUID roomId = UUID.fromString(id);
        member(id, student, "JOINED"); member(id, otherStudent, "JOINED");
        ClassroomFixtures.hand(jdbc, id, student, "WAITING", 1);
        ClassroomFixtures.hand(jdbc, id, otherStudent, "WAITING", 2);
        String past = ClassroomFixtures.call(jdbc, id, teacher, otherStudent, null);
        jdbc.update("UPDATE voice_call SET state='ENDED' WHERE call_id=?", past);
        String active = ClassroomFixtures.call(jdbc, id, teacher, student, null);
        for (int n = 1; n <= 52; n++) {
            String call = n == 25 ? past : active;
            jdbc.update("INSERT INTO call_message(message_id,call_id,sender_id,text,sent_at,room_seq) VALUES(?,?,?,?,CURRENT_TIMESTAMP(3),?)",
                UUID.randomUUID().toString(), call, teacher.userId(), "消息" + n, n);
        }
        jdbc.update("UPDATE classroom_writer SET last_seq=52 WHERE room_id=?", id);
        var visible = snapshots.read(roomId, student);
        assertThat(visible.hands()).hasSize(1); assertThat(visible.hands().get(0).userId()).isEqualTo(student.userId());
        assertThat(visible.activeCall().callId()).isEqualTo(active);
        assertThat(visible.recentMessages()).hasSize(50).allMatch(message -> message.callId().equals(active));
        assertThat(visible.recentMessages()).extracting(message -> Long.parseLong(message.roomSeq())).isSorted();
        assertThat(visible.recentMessages().get(0).roomSeq()).isEqualTo("2");
        var other = snapshots.read(roomId, otherStudent);
        assertThat(other.activeCall()).isNull(); assertThat(other.recentMessages()).hasSize(1);
        assertThat(snapshots.read(roomId, teacher).hands()).hasSize(2);
        Files.createDirectories(Path.of("target", "contract-samples"));
        mapper.writeValue(Path.of("target", "contract-samples", "snapshot-interactions.json").toFile(), visible);
    }

    @Test void largeSequenceIsReturnedAsADecimalString() throws Exception {
        String id = createRoom(1).get("roomId").asText();
        jdbc.update("UPDATE classroom_writer SET last_seq=9007199254740993 WHERE room_id=?", id);
        mvc.perform(get("/api/v1/rooms/" + id + "/snapshot").with(as(teacher))).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.throughSeq").isString()).andExpect(jsonPath("$.data.throughSeq").value("9007199254740993"));
    }

    @Test void concurrentWriteCannotSplitSnapshotStateFromItsSequence() throws Exception {
        UUID id = UUID.fromString(createRoom(2).get("roomId").asText());
        var reading = new CountDownLatch(1); var resume = new CountDownLatch(1);
        RoomRepository target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(repository);
        doAnswer(invocation -> {
            if (Thread.currentThread().getName().equals("snapshot-reader")) {
                reading.countDown();
                assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(target).find(id);
        var pool = Executors.newSingleThreadExecutor(action -> new Thread(action, "snapshot-reader"));
        try {
            var pending = pool.submit(() -> snapshots.read(id, teacher));
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
            rooms.update(id, teacher, UUID.randomUUID(), new RoomModels.Update(1, "已提交的新标题", 2));
            resume.countDown();
            var before = pending.get(10, TimeUnit.SECONDS);
            assertThat(before.throughSeq()).isEqualTo("0"); assertThat(before.room().title()).isEqualTo("原始课堂");
            var after = snapshots.read(id, teacher);
            assertThat(after.throughSeq()).isEqualTo("1"); assertThat(after.room().title()).isEqualTo("已提交的新标题");
            var payload = mapper.readTree(jdbc.queryForObject("SELECT payload FROM room_event WHERE room_id=? AND room_seq>?", String.class, id.toString(), Long.parseLong(before.throughSeq())));
            assertThat(payload.at("/room/title").asText()).isEqualTo(after.room().title());
        } finally { resume.countDown(); pool.shutdownNow(); }
    }

    private void answer(String roomId, String roundId, String userId, String options, boolean correct, long seq) {
        jdbc.update("INSERT INTO answer(answer_id,room_id,round_id,user_id,selected_option_ids,is_correct,accepted_at,room_seq) VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP(3),?)",
            UUID.randomUUID().toString(), roomId, roundId, userId, options, correct, seq);
    }
}
