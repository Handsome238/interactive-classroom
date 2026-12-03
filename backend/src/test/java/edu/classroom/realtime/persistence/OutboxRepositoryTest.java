package edu.classroom.realtime.persistence;

import edu.classroom.realtime.RealtimeDatabase;
import java.time.Instant;
import java.util.HashSet;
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
}
