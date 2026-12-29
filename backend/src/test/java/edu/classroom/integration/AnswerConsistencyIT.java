package edu.classroom.integration;

import edu.classroom.answer.*;
import edu.classroom.classroom.*;
import edu.classroom.shared.api.BusinessException;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AnswerConsistencyIT extends RoundsTestSupport {
    @Autowired AnswerService answers;
    @Autowired RoundService rounds;
    @Autowired RoomLifecycleService lifecycle;
    @Autowired RoomSnapshotService snapshots;
    private final AnswerModels.Submit choice = new AnswerModels.Submit(List.of("opt_a"));

    @Test
    void rollbackRemovesAnswerReceiptEventAndOutboxWithoutSkippingSequence() throws Exception {
        var ids = openedSingleChoiceRound(List.of(student), 60);
        var room = UUID.fromString(ids[0]);
        var round = UUID.fromString(ids[1]);
        var key = UUID.randomUUID();
        long before = seq(ids[0]);
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
            answers.submit(room, round, student, key, choice);
            assertThat(seq(ids[0])).isEqualTo(before + 1);
            checkAnswerRows(ids[0], key, 1);
            status.setRollbackOnly();
        });
        assertThat(seq(ids[0])).isEqualTo(before);
        checkAnswerRows(ids[0], key, 0);
        var retry = answers.submit(room, round, student, key, choice);
        assertThat(retry.result().data().path("roomSeq").asLong()).isEqualTo(before + 1);
        checkAnswerRows(ids[0], key, 1);
    }

    private void checkAnswerRows(String room, UUID key, int expected) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer WHERE room_id=?", Integer.class, room)).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_record WHERE idempotency_key=? AND response_json IS NOT NULL",
                Integer.class, key.toString())).isEqualTo(expected);
        assertThat(eventCount(room, "ANSWER_ACCEPTED")).isEqualTo(expected);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM outbox o JOIN room_event e ON e.event_id=o.event_id
                WHERE e.room_id=? AND e.event_type='ANSWER_ACCEPTED'
                """, Integer.class, room)).isEqualTo(expected);
    }

    @Test
    void snapshotReadDuringSubmissionCanResumeFromItsOwnSequence() throws Exception {
        var ids = openedSingleChoiceRound(List.of(student), 60);
        var room = UUID.fromString(ids[0]);
        var round = UUID.fromString(ids[1]);
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var old = tx.execute(status -> {
            long head = seq(ids[0]); // 固定当前事务的读取视图，再从独立事务提交。
            CompletableFuture.runAsync(() -> answers.submit(room, round, student, UUID.randomUUID(), choice))
                    .orTimeout(10, TimeUnit.SECONDS).join();
            var snapshot = snapshots.read(room, teacher);
            assertThat(snapshot.throughSeq()).isEqualTo(Long.toString(head));
            assertThat(snapshot.statistics().submittedCount()).isZero();
            return snapshot;
        });
        var current = snapshots.read(room, teacher);
        assertThat(current.statistics().submittedCount()).isOne();
        assertThat(snapshots.read(room, student).myAnswer().isCorrect()).isNull();
        var delta = data(write(HttpMethod.GET, "/rooms/" + room + "/events?afterSeq=" + old.throughSeq(),
                student, null, null).andExpect(status().isOk()));
        assertThat(delta.path("events")).hasSize(1);
        assertThat(delta.at("/events/0/type").asText()).isEqualTo("ANSWER_ACCEPTED");
        assertThat(delta.at("/events/0/roomSeq").asText()).isEqualTo(current.throughSeq());
        assertThat(delta.at("/events/0/payload/answer/isCorrect").isNull()).isTrue();
    }

    @Test
    void deadlineAndEndRaceCloseOnceAndRejectLateAnswers() throws Exception {
        var ids = openedSingleChoiceRound(List.of(student), 60);
        var room = UUID.fromString(ids[0]);
        var round = UUID.fromString(ids[1]);
        jdbc.update("UPDATE question_round SET deadline_at=DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 1 SECOND) WHERE round_id=?", ids[1]);
        var start = new CyclicBarrier(4);
        var pool = Executors.newFixedThreadPool(4);
        List<Runnable> actions = List.of(
                () -> answers.submit(room, round, student, UUID.randomUUID(), choice),
                () -> rounds.close(room, round, teacher, UUID.randomUUID(), new RoundModels.Version(2)),
                () -> rounds.autoClose(room),
                () -> lifecycle.end(room, teacher, UUID.randomUUID(), new RoomModels.Version(2)));
        try {
            var jobs = actions.stream().map(action -> pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                    action.run();
                    return "OK";
                } catch (BusinessException e) {
                    return e.code().name();
                }
            })).toList();
            assertThat(jobs.get(0).get(15, TimeUnit.SECONDS)).isEqualTo("ROUND_CLOSED");
            assertThat(jobs.get(1).get(15, TimeUnit.SECONDS)).isIn("OK", "VERSION_CONFLICT");
            for (int i = 2; i < 4; i++) assertThat(jobs.get(i).get(15, TimeUnit.SECONDS)).isEqualTo("OK");
        } finally {
            pool.shutdownNow();
        }
        assertThat(eventCount(ids[0], "ANSWER_ACCEPTED")).isZero();
        assertThat(eventCount(ids[0], "ROUND_CLOSED")).isOne();
        assertThat(jdbc.queryForList("SELECT event_type FROM room_event WHERE room_id=? ORDER BY room_seq", String.class, ids[0]))
                .endsWith("ROUND_CLOSED", "ROOM_ENDED");
    }
}
