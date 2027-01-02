package edu.classroom.realtime.persistence;

import edu.classroom.realtime.RealtimeDatabase;
import java.time.Instant;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class OutboxRepositoryTest {
    private RealtimeDatabase db;
    private OutboxRepository repository;

    @BeforeEach
    void setUp() {
        db = new RealtimeDatabase();
        repository = new OutboxRepository(db.jdbc);
    }

    @Test
    void publishesHighWatermarkFirstAndOnlyConfirmsAcknowledgedEvents() {
        var first = db.addEvent(1, Instant.now().minusSeconds(10));
        var second = db.addEvent(2, Instant.now().minusSeconds(10));
        var third = db.addEvent(3, Instant.now().minusSeconds(10));
        var batch = repository.claimBatch("app-a", 3, 15);
        assertThat(batch).extracting(event -> event.notification().eventId()).containsExactly(third, second, first);
        repository.markConfirmed(java.util.List.of(batch.get(0), batch.get(2)));
        assertThat(db.status(first)).isEqualTo("PUBLISHED");
        assertThat(db.status(second)).isEqualTo("CLAIMED");
        assertThat(db.status(third)).isEqualTo("PUBLISHED");
    }

    @Test
    void concurrentInstancesCannotClaimTheSameLease() throws Exception {
        for (int seq = 1; seq <= 4; seq++) {
            db.addEvent(seq, Instant.now().minusSeconds(10));
        }
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(db.dataSource));
        try {
            var first = pool.submit(() -> {
                ready.countDown();
                start.await();
                return transaction.execute(status -> repository.claimBatch("app-a", 2, 15));
            });
            var second = pool.submit(() -> {
                ready.countDown();
                start.await();
                return transaction.execute(status -> repository.claimBatch("app-b", 2, 15));
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var claimedA = first.get(5, TimeUnit.SECONDS);
            var claimedB = second.get(5, TimeUnit.SECONDS);
            assertThat(claimedA).hasSizeLessThanOrEqualTo(2).allMatch(event -> event.leaseOwner().equals("app-a"));
            assertThat(claimedB).hasSizeLessThanOrEqualTo(2).allMatch(event -> event.leaseOwner().equals("app-b"));
            var ids = new HashSet<String>();
            claimedA.forEach(event -> assertThat(ids.add(event.notification().eventId())).isTrue());
            claimedB.forEach(event -> assertThat(ids.add(event.notification().eventId())).isTrue());
            repository.claimBatch("app-c", 4, 15)
                    .forEach(event -> assertThat(ids.add(event.notification().eventId())).isTrue());
            assertThat(ids).hasSize(4);
            assertThat(repository.claimBatch("app-d", 4, 15)).isEmpty();
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void expiredLeaseCanBeTakenOverAndOldOwnerCannotOverwriteIt() {
        String id = db.addEvent(1, Instant.now().minusSeconds(10));
        var original = repository.claimBatch("app-a", 100, 15).get(0);
        assertThat(repository.claimBatch("app-b", 100, 15)).isEmpty();
        db.jdbc.update("""
            UPDATE outbox SET lease_until = TIMESTAMPADD(SECOND, -1, CURRENT_TIMESTAMP(3)),
                next_attempt_at = TIMESTAMPADD(SECOND, 60, CURRENT_TIMESTAMP(3)) WHERE event_id = ?
            """, id);
        var takeover = repository.claimBatch("app-b", 100, 15).get(0);
        assertThat(takeover.notification().eventId()).isEqualTo(id);
        assertThat(repository.isLeaseActive(original)).isFalse();
        repository.markConfirmed(java.util.List.of(original));
        assertThat(repository.markPublished(original)).isFalse();
        assertThat(repository.markFailed(original, 1, Instant.now().plusSeconds(1), "BROKER_NACK")).isFalse();
        assertThat(db.status(id)).isEqualTo("CLAIMED");
        assertThat(repository.isLeaseActive(takeover)).isTrue();
        assertThat(repository.markPublished(takeover)).isTrue();
        assertThat(db.status(id)).isEqualTo("PUBLISHED");
        assertThat(db.jdbc.queryForObject("SELECT published_at FROM outbox WHERE event_id = ?", java.sql.Timestamp.class, id)).isNotNull();
        assertThat(db.jdbc.queryForMap("SELECT lease_owner, lease_until, last_error_code FROM outbox WHERE event_id = ?", id))
                .allSatisfy((key, value) -> assertThat(value).isNull());
    }

    @Test
    void eligibilityOrderingAndBatchLimitUseBaselineColumns() {
        String recent = db.addEvent(1, Instant.now().minusSeconds(5));
        String older = db.addEvent(2, Instant.now().minusSeconds(10));
        String future = db.addEvent(3, Instant.now().minusSeconds(20));
        String published = db.addEvent(4, Instant.now().minusSeconds(30));
        db.jdbc.update("UPDATE outbox SET next_attempt_at = TIMESTAMPADD(SECOND, 60, CURRENT_TIMESTAMP(3)) WHERE event_id = ?", future);
        repository.markPublished(published);
        assertThat(repository.claimBatch("app-a", 1, 15)).singleElement()
                .satisfies(event -> assertThat(event.notification().eventId()).isEqualTo(older));
        assertThat(repository.claimBatch("app-b", 10, 15)).singleElement()
                .satisfies(event -> assertThat(event.notification().eventId()).isEqualTo(recent));
        assertThat(db.status(future)).isEqualTo("PENDING");
        repository.markFailed(recent, 1, Instant.now().plusSeconds(1), "BROKER_NACK");
        assertThat(db.status(recent)).isEqualTo("PENDING");
    }

    @Test
    void pendingMetricsIncludeClaimedAndBackoffAgeUsesEventTime() {
        assertThat(repository.countPendingAndClaimed()).isZero();
        assertThat(repository.oldestPendingAgeSeconds()).isZero();
        String oldest = db.addEvent(1, Instant.now().minusSeconds(30));
        String newer = db.addEvent(2, Instant.now().minusSeconds(10));
        repository.claimBatch("app-a", 1, 15);
        assertThat(repository.countPendingAndClaimed()).isEqualTo(2);
        repository.markFailed(oldest, 5, Instant.now().plusSeconds(30), "CONFIRM_TIMEOUT");
        assertThat(repository.metricsSnapshot().pendingAndClaimed()).isEqualTo(2);
        assertThat(repository.oldestPendingAgeSeconds()).isBetween(29.0, 40.0);
        repository.markPublished(oldest);
        assertThat(repository.countPendingAndClaimed()).isEqualTo(1);
        assertThat(repository.oldestPendingAgeSeconds()).isBetween(9.0, 20.0);
        repository.markPublished(newer);
        assertThat(repository.metricsSnapshot().pendingAndClaimed()).isZero();
        assertThat(repository.metricsSnapshot().oldestPendingAgeSeconds()).isZero();
    }

    @Test
    void claimFixtureCleanupAllowsTwoRunsInOneDatabaseAndPreservesOrdinaryRows() {
        db.jdbc.execute("ALTER TABLE classroom ADD title VARCHAR(100) DEFAULT 'realtime-outbox-claim-it'");
        db.jdbc.execute("CREATE TABLE app_user(user_id CHAR(36) PRIMARY KEY, username VARCHAR(64), role VARCHAR(16), password_hash VARCHAR(100))");
        db.jdbc.execute("CREATE TABLE question_round(room_id CHAR(36))");
        db.jdbc.execute("CREATE TABLE room_snapshot(room_id CHAR(36) REFERENCES classroom(room_id), through_seq BIGINT)");
        db.jdbc.update("INSERT INTO app_user VALUES(?,?,'TEACHER','test-only-unused-hash')", db.ownerId, db.ownerId);
        String ordinaryOwner = UUID.randomUUID().toString();
        db.jdbc.update("INSERT INTO app_user VALUES(?,?,'TEACHER','ordinary-password-hash')", ordinaryOwner, ordinaryOwner);
        db.jdbc.update("UPDATE classroom SET owner_id=?,title='原始课堂' WHERE room_id=?", ordinaryOwner, db.roomId);
        String ordinaryEvent = db.addEvent(1, Instant.now().minusSeconds(30));
        db.jdbc.update("UPDATE room_event SET event_type='ROOM_UPDATED' WHERE event_id=?", ordinaryEvent);
        db.jdbc.update("""
            UPDATE outbox SET next_attempt_at='2000-01-01 00:00:00.000', status='CLAIMED',
                lease_owner='ordinary-app', lease_until=TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP(3)) WHERE event_id=?
            """, ordinaryEvent);
        var legacy = claimFixture();
        db.jdbc.update("UPDATE classroom SET title='原始课堂' WHERE room_id=?", legacy.room());
        var legacyClaim = repository.claimBatch("old-run", 1, 30).get(0);
        assertThat(legacy.ids()).contains(legacyClaim.notification().eventId());
        OutboxClaimTestData.cleanLegacyRooms(db.jdbc);
        assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM classroom WHERE room_id=?", Integer.class, legacy.room())).isZero();
        long baseline = repository.countPendingAndClaimed();
        assertThat(baseline).isEqualTo(1);
        var allIds = new HashSet<String>();
        for (int run = 0; run < 2; run++) {
            OutboxClaimTestData.cleanLegacyRooms(db.jdbc);
            var fixture = claimFixture();
            try {
                var claims = new java.util.ArrayList<>(repository.claimBatch("app-a", 6, 30));
                claims.addAll(repository.claimBatch("app-b", 6, 30));
                assertThat(claims).hasSize(12).extracting(event -> event.notification().eventId())
                        .containsExactlyInAnyOrderElementsOf(fixture.ids());
                claims.forEach(event -> assertThat(allIds.add(event.notification().eventId())).isTrue());
                var stale = claims.get(0);
                db.jdbc.update("UPDATE outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(3)) WHERE event_id=?",
                        stale.notification().eventId());
                var takeover = repository.claimBatch("takeover", 1, 30).get(0);
                assertThat(takeover.notification().eventId()).isEqualTo(stale.notification().eventId());
                assertThat(repository.markPublished(stale)).isFalse();
                assertThat(repository.markFailed(takeover, 1, Instant.now().plusSeconds(10), "CONFIRM_TIMEOUT")).isTrue();
                assertThat(repository.markPublished(claims.get(1))).isTrue();
                assertThat(repository.countPendingAndClaimed()).isEqualTo(baseline + 11);
            } finally { OutboxClaimTestData.cleanRoom(db.jdbc, fixture.room()); }
            assertThat(repository.countPendingAndClaimed()).isEqualTo(baseline);
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM room_event", Integer.class)).isEqualTo(1);
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM room_snapshot", Integer.class)).isZero();
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM classroom_writer", Integer.class)).isEqualTo(1);
            assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM classroom", Integer.class)).isEqualTo(1);
            assertThat(db.status(ordinaryEvent)).isEqualTo("CLAIMED");
        }
        assertThat(allIds).hasSize(24);
    }

    private ClaimFixture claimFixture() {
        String room = UUID.randomUUID().toString();
        db.createRoom(room, 12);
        db.jdbc.update("INSERT INTO room_snapshot VALUES(?,0)", room);
        var ids = new HashSet<String>();
        for (int seq = 1; seq <= 12; seq++) {
            String id = UUID.randomUUID().toString(); ids.add(id);
            db.jdbc.update("""
                INSERT INTO room_event VALUES(?,?,?,'ROOM_UPDATED',? FORMAT JSON,1,CURRENT_TIMESTAMP(3),?)
                """, id, room, seq, "{\"roomId\":\"" + room + "\"}", UUID.randomUUID().toString());
            db.jdbc.update("INSERT INTO outbox(event_id,next_attempt_at) VALUES(?,'2000-01-01 00:00:00.000')", id);
        }
        return new ClaimFixture(room, ids);
    }

    private record ClaimFixture(String room, java.util.Set<String> ids) { }
}
