package edu.classroom.integration;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.classroom.RoomModels;
import edu.classroom.identity.SessionUser;
import edu.classroom.interaction.InteractionViews;
import edu.classroom.question.RoundViews;
import edu.classroom.realtime.application.MissingEventReconciler;
import edu.classroom.realtime.application.RoomWakeupDispatcher;
import edu.classroom.realtime.persistence.OutboxRepository;
import edu.classroom.realtime.persistence.OutboxClaimTestData;
import edu.classroom.realtime.persistence.OutboxRepository.ClaimedEvent;
import edu.classroom.realtime.persistence.RoomSequenceRepository;
import edu.classroom.replay.ReplaySnapshotService;
import edu.classroom.shared.event.EventAppender;
import edu.classroom.shared.event.EventType;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 仅由 integration profile 在真实 MySQL/Flyway 上运行，不以 H2 替代。 */
class RealtimeMySqlIT extends ClassroomIntegrationSupport {
    @Autowired OutboxRepository outbox;
    @Autowired RoomSequenceRepository sequences;
    @Autowired EventAppender appender;
    @Autowired ClassroomWriter writer;
    @Autowired InteractionViews interactions;
    @Autowired ReplaySnapshotService replaySnapshots;

    @org.junit.jupiter.api.RepeatedTest(5)
    void concurrentClaimsLeaseTakeoverFailureAndMetricsUseRealInnoDb() throws Exception {
        OutboxClaimTestData.cleanLegacyRooms(jdbc);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).startsWith("8.");
        assertThat(jdbc.queryForObject("SELECT ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='outbox'",
                String.class)).isEqualToIgnoringCase("InnoDB");
        assertThat(jdbc.queryForObject("""
            SELECT COUNT(*) FROM flyway_schema_history WHERE success=1
                AND script IN ('V001__baseline.sql','V101__room_membership_lookup_indexes.sql','V102__published_round_event_lookup.sql')
            """, Integer.class)).isEqualTo(3);
        String room = createRoom(2).path("roomId").asText();
        try {
            jdbc.update("UPDATE classroom SET title='realtime-outbox-claim-it' WHERE room_id=?", room);
            long pendingBefore = outbox.countPendingAndClaimed();
            var expectedIds = new HashSet<String>();
            for (int i = 0; i < 12; i++) {
                expectedIds.add(append(room, EventType.ROOM_UPDATED, Map.of("roomId", room)).eventId().toString());
            }
            // 仅把本测试记录排到队首，不改变其他集成测试创建的 Outbox。
            jdbc.update("""
                UPDATE outbox o JOIN room_event e ON e.event_id=o.event_id
                SET o.next_attempt_at='2000-01-01 00:00:00.000' WHERE e.room_id=?
                """, room);
            jdbc.update("UPDATE room_event SET occurred_at=TIMESTAMPADD(SECOND,-30,CURRENT_TIMESTAMP(3)) WHERE room_id=?", room);
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            var claims = new ArrayList<ClaimedEvent>();
            try {
                var first = pool.submit(() -> {
                    ready.countDown(); start.await(); return outbox.claimBatch("app-a", 6, 30);
                });
                var second = pool.submit(() -> {
                    ready.countDown(); start.await(); return outbox.claimBatch("app-b", 6, 30);
                });
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                var a = first.get(10, TimeUnit.SECONDS);
                var b = second.get(10, TimeUnit.SECONDS);
                assertThat(a).hasSizeLessThanOrEqualTo(6).allMatch(event -> event.leaseOwner().equals("app-a"));
                assertThat(b).hasSizeLessThanOrEqualTo(6).allMatch(event -> event.leaseOwner().equals("app-b"));
                claims.addAll(a); claims.addAll(b);
                int remaining = expectedIds.size() - claims.size();
                if (remaining > 0) {
                    claims.addAll(outbox.claimBatch(a.isEmpty() ? "app-a" : b.isEmpty() ? "app-b" : "app-a", remaining, 30));
                }
                assertThat(claims).hasSize(12);
                assertThat(claims).extracting(event -> event.notification().eventId())
                        .doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expectedIds);
                assertThat(claims).extracting(ClaimedEvent::leaseOwner).contains("app-a", "app-b");
            } finally {
                start.countDown(); pool.shutdownNow();
            }

            var stale = claims.stream().filter(event -> event.leaseOwner().equals("app-a")).findFirst().orElseThrow();
            String staleId = stale.notification().eventId();
            jdbc.update("UPDATE outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(3)) WHERE event_id=?", staleId);
            var takeover = outbox.claimBatch("app-b", 1, 30).get(0);
            assertThat(takeover.notification().eventId()).isEqualTo(staleId);
            assertThat(outbox.markPublished(stale)).isFalse();
            assertThat(outbox.markFailed(stale, 1, Instant.now().plusSeconds(1), "BROKER_NACK")).isFalse();
            assertThat(outbox.isLeaseActive(takeover)).isTrue();
            Instant retryAt = Instant.now().truncatedTo(ChronoUnit.MILLIS).plusSeconds(10);
            assertThat(outbox.markFailed(takeover, 1, retryAt, "CONFIRM_TIMEOUT")).isTrue();
            var failed = jdbc.queryForMap("SELECT status,attempts,next_attempt_at,lease_owner,lease_until,last_error_code FROM outbox WHERE event_id=?", staleId);
            assertThat(failed.get("status")).isEqualTo("PENDING");
            assertThat(failed.get("attempts")).isEqualTo(1);
            assertThat(((Timestamp) failed.get("next_attempt_at")).toInstant()).isEqualTo(retryAt);
            assertThat(failed.get("lease_owner")).isNull(); assertThat(failed.get("lease_until")).isNull();
            assertThat(failed.get("last_error_code")).isEqualTo("CONFIRM_TIMEOUT");
            var snapshot = outbox.metricsSnapshot();
            assertThat(snapshot.pendingAndClaimed()).isEqualTo(pendingBefore + 12);
            assertThat(snapshot.oldestPendingAgeSeconds()).isGreaterThanOrEqualTo(29);
            var published = claims.stream().filter(event -> !event.notification().eventId().equals(staleId)).findFirst().orElseThrow();
            assertThat(outbox.markPublished(published)).isTrue();
            assertThat(jdbc.queryForObject("SELECT status FROM outbox WHERE event_id=?", String.class, published.notification().eventId())).isEqualTo("PUBLISHED");
            assertThat(outbox.metricsSnapshot().pendingAndClaimed()).isEqualTo(pendingBefore + 11);
        } finally {
            OutboxClaimTestData.cleanRoom(jdbc, room);
        }
    }

    @Test
    void writerSequencesAndReconciliationWakeOnlyActiveRooms() throws Exception {
        String room = createRoom(2).path("roomId").asText();
        String inactive = createRoom(2).path("roomId").asText();
        var observed = new ArrayList<String>();
        var dispatcher = new RoomWakeupDispatcher();
        var reconciler = new MissingEventReconciler(dispatcher, sequences);
        try (var subscription = dispatcher.register(room, observed::add)) {
            assertThat(sequences.findLastSequences(Set.of(room))).containsExactlyEntriesOf(Map.of(room, "0"));
            reconciler.reconcileOnce();
            assertThat(observed).isEmpty();
            append(room, EventType.ROOM_STARTED, Map.of("roomId", room));
            jdbc.update("UPDATE classroom_writer SET last_seq=100 WHERE room_id=?", inactive);
            reconciler.reconcileOnce(); reconciler.reconcileOnce();
            assertThat(observed).containsExactly("1");
            jdbc.update("UPDATE classroom_writer SET last_seq=9007199254740993 WHERE room_id=?", room);
            assertThat(sequences.findLastSequences(Set.of(room))).containsEntry(room, "9007199254740993");
            reconciler.reconcileOnce();
            assertThat(observed).containsExactly("1", "9007199254740993");
            assertThat(dispatcher.activeRooms()).containsOnlyKeys(room);
        }
        assertThat(dispatcher.activeRooms()).isEmpty();
    }

    @Test
    void eventsHttpProjectsAllFifteenTypesAndKeepsHistoricalCorrectnessPrivate() throws Exception {
        String room = seedAllEventTypes();
        var teacherPage = data(events(room, teacher, "0", null, null).andExpect(status().isOk()));
        assertThat(teacherPage.path("events")).hasSize(16);
        var types = new HashSet<String>();
        teacherPage.path("events").forEach(event -> types.add(event.path("type").asText()));
        assertThat(types).containsExactlyInAnyOrderElementsOf(Arrays.stream(EventType.values()).map(Enum::name).toList());
        assertThat(atSequence(teacherPage, 10).at("/payload/answer/isCorrect").asBoolean()).isTrue();
        assertThat(atSequence(teacherPage, 11).at("/payload/answer/isCorrect").asBoolean()).isFalse();
        assertThat(atSequence(teacherPage, 8).at("/payload/round/solution").isObject()).isTrue();
        assertThat(atSequence(teacherPage, 8).at("/payload/round/eligible").asBoolean()).isFalse();
        assertThat(atSequence(teacherPage, 1).at("/payload/room/joinCode").isTextual()).isTrue();
        assertThat(jdbc.queryForObject("SELECT JSON_TYPE(payload) FROM room_event WHERE room_id=? AND room_seq=8", String.class, room)).isEqualTo("OBJECT");

        var studentPage = data(events(room, student, "0", null, null).andExpect(status().isOk()));
        assertThat(studentPage.path("events")).hasSize(12);
        assertThat(atSequence(studentPage, 5).isMissingNode()).isTrue();
        assertThat(atSequence(studentPage, 6).isMissingNode()).isTrue();
        assertThat(atSequence(studentPage, 7).isMissingNode()).isTrue();
        assertThat(atSequence(studentPage, 11).isMissingNode()).isTrue();
        assertThat(atSequence(studentPage, 8).at("/payload/round/solution").isNull()).isTrue();
        assertThat(atSequence(studentPage, 8).at("/payload/round/eligible").asBoolean()).isTrue();
        assertThat(atSequence(studentPage, 8).at("/payload/round/options/0/optionId").asText()).isEqualTo("b");
        assertThat(atSequence(studentPage, 8).at("/payload/round/options/1/optionId").asText()).isEqualTo("a");
        for (long seq = 1; seq <= 3; seq++) {
            assertThat(atSequence(studentPage, seq).at("/payload/room/joinCode").isNull()).isTrue();
        }
        // 当前轮次已公布，查询历史公布前的答案仍不可见正确性。
        assertThat(atSequence(studentPage, 10).at("/payload/answer/isCorrect").isNull()).isTrue();
        assertThat(atSequence(studentPage, 12).at("/payload/solution/correctOptionIds/0").asText()).isEqualTo("a");
        var history = data(events(room, student, "9", "10", "1").andExpect(status().isOk()));
        assertThat(history.at("/events/0/payload/answer/isCorrect").isNull()).isTrue();
        assertThat(studentPage.path("scannedThroughSeq").asText()).isEqualTo("16");
        assertThat(studentPage.path("headSeq").asText()).isEqualTo("16");
        assertThat(studentPage.path("hasMore").asBoolean()).isFalse();
        var unrelated = data(events(room, otherStudent, "14", null, null).andExpect(status().isOk()));
        assertThat(unrelated.path("events")).isEmpty();
        assertThat(unrelated.path("scannedThroughSeq").asText()).isEqualTo("16");
    }

    @Test
    void invisibleHttpPagesAdvanceTheRawScanAndRespectTheFixedHead() throws Exception {
        String room = seedAllEventTypes();
        var partial = data(events(room, student, "4", "8", "2").andExpect(status().isOk()));
        assertThat(partial.path("events")).isEmpty();
        assertThat(partial.path("scannedThroughSeq").asText()).isEqualTo("6");
        assertThat(partial.path("headSeq").asText()).isEqualTo("8");
        assertThat(partial.path("hasMore").asBoolean()).isTrue();
        var hidden = data(events(room, student, "4", "7", "200").andExpect(status().isOk()));
        assertThat(hidden.path("events")).isEmpty();
        assertThat(hidden.path("scannedThroughSeq").asText()).isEqualTo("7");
        assertThat(hidden.path("headSeq").asText()).isEqualTo("7");
        assertThat(hidden.path("hasMore").asBoolean()).isFalse();
    }

    @Test
    void httpCursorErrorsAndLeftKickedAccessUseTheSharedContracts() throws Exception {
        String room = seedAllEventTypes();
        events(room, student, "17", null, null).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CURSOR_AHEAD"));
        events(room, student, "9", "8", null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        jdbc.update("UPDATE membership SET state='LEFT' WHERE room_id=? AND user_id=?", room, student.userId());
        events(room, student, "0", null, null).andExpect(status().isOk());
        jdbc.update("UPDATE membership SET state='KICKED' WHERE room_id=? AND user_id=?", room, student.userId());
        events(room, student, "0", null, null).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        jdbc.update("DELETE o FROM outbox o JOIN room_event e ON e.event_id=o.event_id WHERE e.room_id=? AND e.room_seq<=3", room);
        jdbc.update("DELETE FROM room_event WHERE room_id=? AND room_seq<=3", room);
        events(room, teacher, "0", null, null).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("CURSOR_EXPIRED"));
        events(room, teacher, "3", null, null).andExpect(status().isOk());
    }

    @Test
    void replayManifestSnapshotAndEventsPaginationAlignAcrossGAndC() throws Exception {
        String room = createRoom(3).path("roomId").asText();
        member(room, student, "JOINED");
        member(room, otherStudent, "JOINED");
        write(HttpMethod.POST, "/rooms/" + room + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
                .andExpect(status().isOk());
        var fixtures = new ReplayFixtures(jdbc, mapper, transactions, writer, appender);
        String kp = fixtures.knowledgePoint(teacher.userId(), "C-G联调回放");
        String q = fixtures.question(teacher.userId(), kp, "回放与事件分页协同", "2026-12-01 09:00:00");
        String round = fixtures.round(room, q, List.of(student.userId(), otherStudent.userId()), null);
        fixtures.open(room, round);
        fixtures.answer(room, round, student.userId(), List.of("a"), true);
        fixtures.answer(room, round, otherStudent.userId(), List.of("b"), false);
        fixtures.close(room, round);
        long closedSeq = seq(room);
        assertThat(replaySnapshots.generate(UUID.fromString(room))).isTrue();
        fixtures.reveal(room, round);
        long revealedSeq = seq(room);
        fixtures.hand(room, otherStudent.userId(), 1);
        long headSeq = seq(room);

        // API-42（G）固定上界 -> API-43（G）定位历史未公布快照 -> API-41（C）分页补齐至 headSeq（含空可见页推进）。
        var manifest = data(mvc.perform(get("/api/v1/rooms/" + room + "/replay").with(as(student)))
                .andExpect(status().isOk()));
        assertThat(manifest.path("firstSeq").asText()).isEqualTo("1");
        assertThat(manifest.path("headSeq").asText()).isEqualTo(Long.toString(headSeq));
        assertThat(manifest.path("snapshotIntervalEvents").asInt()).isEqualTo(200);
        assertThat(manifest.path("mediaIncluded").asBoolean()).isFalse();

        var located = data(mvc.perform(get("/api/v1/rooms/" + room + "/replay/snapshot")
                        .with(as(student)).param("atSeq", Long.toString(closedSeq)))
                .andExpect(status().isOk()));
        assertThat(located.path("snapshotSeq").asText()).isEqualTo(Long.toString(closedSeq));
        assertThat(located.at("/snapshot/room/joinCode").isNull()).isTrue();
        assertThat(located.at("/snapshot/activeRound/state").asText()).isEqualTo("CLOSED");
        assertThat(located.at("/snapshot/activeRound/solution").isNull()).isTrue();
        assertThat(located.at("/snapshot/myAnswer/isCorrect").isNull()).isTrue();

        var page1 = data(events(room, student, located.path("snapshotSeq").asText(), Long.toString(headSeq), "1")
                .andExpect(status().isOk()));
        assertThat(page1.path("events")).hasSize(1);
        assertThat(page1.at("/events/0/type").asText()).isEqualTo("ROUND_REVEALED");
        assertThat(page1.at("/events/0/payload/solution/correctOptionIds/0").asText()).isEqualTo("a");
        assertThat(page1.path("scannedThroughSeq").asText()).isEqualTo(Long.toString(revealedSeq));
        assertThat(page1.path("hasMore").asBoolean()).isTrue();

        // 最后一条为他人的 HAND_RAISED，对当前学生不可见，但游标仍推进至 headSeq 且 hasMore=false。
        var page2 = data(events(room, student, page1.path("scannedThroughSeq").asText(), Long.toString(headSeq), "1")
                .andExpect(status().isOk()));
        assertThat(page2.path("events")).isEmpty();
        assertThat(page2.path("scannedThroughSeq").asText()).isEqualTo(Long.toString(headSeq));
        assertThat(page2.path("hasMore").asBoolean()).isFalse();

        // 当前数据库已公布答案，但按历史窗口（<= closedSeq）通过 API-41 补齐仍不提前暴露正确性。
        var beforeReveal = data(events(room, student, "0", Long.toString(closedSeq), "200").andExpect(status().isOk()));
        var opened = beforeReveal.path("events").findValuesAsText("type");
        assertThat(opened).contains("ROUND_OPENED", "ANSWER_ACCEPTED", "ROUND_CLOSED");
        for (JsonNode event : beforeReveal.path("events")) {
            if (event.path("type").asText().equals("ROUND_OPENED")) {
                assertThat(event.at("/payload/round/solution").isNull()).isTrue();
                assertThat(event.at("/payload/round/options/0/optionId").asText()).isEqualTo("b");
            }
            if (event.path("type").asText().equals("ANSWER_ACCEPTED")) {
                assertThat(event.at("/payload/userId").asText()).isEqualTo(student.userId());
                assertThat(event.at("/payload/answer/isCorrect").isNull()).isTrue();
            }
        }

        // LEFT 学生保留回放链路访问权；KICKED 学生在 API-42/43/41 全部返回 403。
        jdbc.update("UPDATE membership SET state='LEFT' WHERE room_id=? AND user_id=?", room, student.userId());
        mvc.perform(get("/api/v1/rooms/" + room + "/replay").with(as(student))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/rooms/" + room + "/replay/snapshot").with(as(student))
                .param("atSeq", Long.toString(closedSeq))).andExpect(status().isOk());
        events(room, student, Long.toString(closedSeq), Long.toString(headSeq), "200").andExpect(status().isOk());

        jdbc.update("UPDATE membership SET state='KICKED' WHERE room_id=? AND user_id=?", room, student.userId());
        mvc.perform(get("/api/v1/rooms/" + room + "/replay").with(as(student))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/rooms/" + room + "/replay/snapshot").with(as(student))
                .param("atSeq", Long.toString(closedSeq))).andExpect(status().isForbidden());
        events(room, student, Long.toString(closedSeq), Long.toString(headSeq), "200").andExpect(status().isForbidden());

        // 模拟早期事件裁剪后（room_seq <= 2 被删除，earliest=3），API-43 与 API-41 对 410 CURSOR_EXPIRED 口径一致。
        jdbc.update("DELETE o FROM outbox o JOIN room_event e ON e.event_id=o.event_id WHERE e.room_id=? AND e.room_seq<=2", room);
        jdbc.update("DELETE FROM room_event WHERE room_id=? AND room_seq<=2", room);
        mvc.perform(get("/api/v1/rooms/" + room + "/replay/snapshot").with(as(teacher)).param("atSeq", "1"))
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("CURSOR_EXPIRED"));
        events(room, teacher, "1", null, null)
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("CURSOR_EXPIRED"));
        mvc.perform(get("/api/v1/rooms/" + room + "/replay/snapshot").with(as(teacher))
                .param("atSeq", Long.toString(closedSeq))).andExpect(status().isOk());
        events(room, teacher, "2", Long.toString(headSeq), "200").andExpect(status().isOk());
    }

    @Test
    void snapshotAndEventsCatchupReconcileWithoutGapsOrDuplicates() throws Exception {
        String room = createRoom(3).path("roomId").asText();
        member(room, student, "JOINED");
        member(room, otherStudent, "JOINED");
        write(HttpMethod.POST, "/rooms/" + room + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
                .andExpect(status().isOk());
        var initialSnapshot = data(mvc.perform(get("/api/v1/rooms/" + room + "/snapshot").with(as(student)))
                .andExpect(status().isOk()));
        String baseSeq = initialSnapshot.path("throughSeq").asText();
        assertThat(initialSnapshot.at("/room/state").asText()).isEqualTo("RUNNING");
        assertThat(initialSnapshot.at("/room/joinCode").isNull()).isTrue();

        var fixtures = new ReplayFixtures(jdbc, mapper, transactions, writer, appender);
        String kp = fixtures.knowledgePoint(teacher.userId(), "快照与补齐对账");
        String q = fixtures.question(teacher.userId(), kp, "T09对账题目", "2026-12-01 10:00:00");
        String round = fixtures.round(room, q, List.of(student.userId(), otherStudent.userId()), null);
        fixtures.open(room, round);
        fixtures.answer(room, round, student.userId(), List.of("a"), true);
        fixtures.answer(room, round, otherStudent.userId(), List.of("b"), false);
        fixtures.close(room, round);
        fixtures.reveal(room, round);
        write(HttpMethod.POST, "/rooms/" + room + "/end", teacher, Map.of("expectedVersion", 2), UUID.randomUUID())
                .andExpect(status().isOk());
        long finalSeq = seq(room);

        // 分页补齐，且传入超过当前上界的 untilSeq，验证服务端截断至真实 headSeq 且不丢不重。
        String cursor = baseSeq;
        long previousEventSeq = Long.parseLong(baseSeq);
        var seenIds = new HashSet<String>();
        var seenTypes = new ArrayList<String>();
        boolean hasMore = true;
        int guard = 0;
        while (hasMore && guard++ < 20) {
            var page = data(events(room, student, cursor, Long.toString(finalSeq + 100), "2")
                    .andExpect(status().isOk()));
            assertThat(page.path("headSeq").asText()).isEqualTo(Long.toString(finalSeq));
            for (JsonNode event : page.path("events")) {
                long eventSeq = Long.parseLong(event.path("roomSeq").asText());
                assertThat(eventSeq).isGreaterThan(previousEventSeq).isLessThanOrEqualTo(finalSeq);
                previousEventSeq = eventSeq;
                assertThat(seenIds.add(event.path("eventId").asText())).isTrue();
                String type = event.path("type").asText();
                seenTypes.add(type);
                if (type.equals("ANSWER_ACCEPTED")) {
                    assertThat(event.at("/payload/userId").asText()).isEqualTo(student.userId());
                }
                if (type.equals("ROOM_ENDED")) {
                    assertThat(event.at("/payload/room/joinCode").isNull()).isTrue();
                }
            }
            cursor = page.path("scannedThroughSeq").asText();
            hasMore = page.path("hasMore").asBoolean();
        }
        assertThat(hasMore).isFalse();
        assertThat(cursor).isEqualTo(Long.toString(finalSeq));
        assertThat(seenTypes).containsExactly("ROUND_OPENED", "ANSWER_ACCEPTED", "ROUND_CLOSED", "ROUND_REVEALED", "ROOM_ENDED");
        var endedSnapshot = data(mvc.perform(get("/api/v1/rooms/" + room + "/snapshot").with(as(student)))
                .andExpect(status().isOk()));
        assertThat(endedSnapshot.path("throughSeq").asText()).isEqualTo(cursor);
    }

    private String seedAllEventTypes() throws Exception {
        JsonNode originalRoom = createRoom(3);
        String room = originalRoom.path("roomId").asText();
        member(room, student, "JOINED"); member(room, otherStudent, "JOINED");
        String roundId = ClassroomFixtures.round(jdbc, room, teacher, "DRAFT", student, otherStudent);
        String handId = ClassroomFixtures.hand(jdbc, room, student, "WAITING", 1);
        String callId = ClassroomFixtures.call(jdbc, room, teacher, student, handId);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var question = jdbc.queryForMap("""
            SELECT r.question_id,v.knowledge_point_id FROM question_round r JOIN question_version v
                ON v.question_id=r.question_id AND v.version=r.question_version WHERE r.round_id=?
            """, roundId);
        var solution = new RoundViews.Solution(List.of("a"), "公布前只允许教师查看");
        var round = new RoundViews.Round(roundId, room, question.get("question_id").toString(), 1, "OPEN", 2,
                "SINGLE", "测试题目", List.of(new RoundViews.Option("a", "第一项"), new RoundViews.Option("b", "第二项")),
                question.get("knowledge_point_id").toString(), 60, now, now.plusSeconds(60), 2, false, solution, null);
        append(room, EventType.ROOM_UPDATED, Map.of("room", originalRoom));
        var startedRoom = (com.fasterxml.jackson.databind.node.ObjectNode) originalRoom.deepCopy();
        startedRoom.put("state", "RUNNING").put("version", 2);
        append(room, EventType.ROOM_STARTED, Map.of("room", startedRoom));
        var endedRoom = (com.fasterxml.jackson.databind.node.ObjectNode) startedRoom.deepCopy();
        endedRoom.put("state", "ENDED").put("version", 3).put("endedAt", now.toString());
        append(room, EventType.ROOM_ENDED, Map.of("room", endedRoom));
        append(room, EventType.MEMBER_JOINED, Map.of("member", new RoomModels.Member(student, "JOINED", false, now, now)));
        append(room, EventType.MEMBER_LEFT, Map.of("userId", otherStudent.userId()));
        append(room, EventType.MEMBER_KICKED, Map.of("userId", otherStudent.userId(), "reason", "历史移出事件"));
        var draft = mapper.valueToTree(round);
        ((com.fasterxml.jackson.databind.node.ObjectNode) draft).put("state", "DRAFT").putNull("openedAt").putNull("deadlineAt");
        append(room, EventType.ROUND_CREATED, Map.of("round", draft));
        append(room, EventType.ROUND_OPENED, Map.of("round", round));
        append(room, EventType.ROUND_CLOSED, Map.of("roundId", roundId, "version", 3, "closedAt", now));
        append(room, EventType.ANSWER_ACCEPTED, Map.of("userId", student.userId(), "answer",
                new RoundViews.Answer(UUID.randomUUID().toString(), roundId, List.of("a"), now, "10", true)));
        append(room, EventType.ANSWER_ACCEPTED, Map.of("userId", otherStudent.userId(), "answer",
                new RoundViews.Answer(UUID.randomUUID().toString(), roundId, List.of("b"), now, "11", false)));
        append(room, EventType.ROUND_REVEALED, Map.of("roundId", roundId, "version", 4, "solution", solution));
        append(room, EventType.HAND_RAISED, Map.of("hand", new InteractionViews.Hand(handId, student.userId(), student.displayName(), "WAITING", now, "1")));
        append(room, EventType.HAND_CANCELLED, Map.of("handId", handId, "userId", student.userId()));
        append(room, EventType.CALL_CHANGED, Map.of("call", interactions.call(callId)));
        var message = new InteractionViews.Message(UUID.randomUUID().toString(), callId, teacher.userId(), "通话双方可见", now, "16");
        append(room, EventType.CALL_TEXT, Map.of("message", message));
        jdbc.update("INSERT INTO call_message(message_id,call_id,sender_id,text,sent_at,room_seq) VALUES(?,?,?,?,?,?)",
                message.messageId(), callId, teacher.userId(), message.text(), Timestamp.from(now), 16);
        jdbc.update("UPDATE question_round SET state='REVEALED',version=4,revealed_at=CURRENT_TIMESTAMP(3) WHERE round_id=?", roundId);
        assertThat(seq(room)).isEqualTo(16);
        return room;
    }

    private EventAppender.Receipt append(String room, EventType type, Object payload) {
        UUID roomId = UUID.fromString(room);
        return new TransactionTemplate(transactions).execute(status -> {
            writer.lock(roomId);
            return appender.append(roomId, type, payload);
        });
    }

    private ResultActions events(String room, SessionUser viewer, String after, String until, String limit) throws Exception {
        var request = get("/api/v1/rooms/" + room + "/events").with(as(viewer)).param("afterSeq", after);
        if (until != null) { request.param("untilSeq", until); }
        if (limit != null) { request.param("limit", limit); }
        return mvc.perform(request);
    }

    private JsonNode atSequence(JsonNode page, long seq) {
        for (JsonNode event : page.path("events")) {
            if (event.path("roomSeq").asText().equals(Long.toString(seq))) { return event; }
        }
        return mapper.missingNode();
    }
}
