package edu.classroom.realtime.persistence;

import edu.classroom.realtime.domain.OutboxMetricsSnapshot;
import edu.classroom.realtime.domain.OutboxNotification;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OutboxRepository {
    private static final String ELIGIBLE = """
        ((status = 'PENDING' AND next_attempt_at <= CURRENT_TIMESTAMP(3))
         OR (status = 'CLAIMED' AND lease_until <= CURRENT_TIMESTAMP(3)))
        """;
    private static final String LEASE_FENCE = """
         AND status = 'CLAIMED' AND lease_owner = ? AND lease_until = ?
         AND lease_until > CURRENT_TIMESTAMP(3)
        """;
    private static final String PUBLISHED = """
        UPDATE outbox SET status = 'PUBLISHED', published_at = CURRENT_TIMESTAMP(3),
            lease_owner = NULL, lease_until = NULL, last_error_code = NULL WHERE event_id = ?
        """;
    private static final String FAILED = """
        UPDATE outbox SET status = 'PENDING', attempts = ?, next_attempt_at = ?,
            lease_owner = NULL, lease_until = NULL, last_error_code = ? WHERE event_id = ?
        """;
    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public List<ClaimedEvent> claimBatch(String instanceId, int limit, int leaseSeconds) {
        if (limit < 1 || leaseSeconds < 1) {
            throw new IllegalArgumentException("Batch size and lease must be positive");
        }
        var candidates = jdbc.query("SELECT event_id FROM outbox WHERE " + ELIGIBLE
                + " ORDER BY next_attempt_at, event_id LIMIT ?", (rs, row) -> rs.getString(1), limit);
        var claimed = new ArrayList<ClaimedEvent>();
        for (String eventId : candidates) {
            // 条件更新在数据库内竞争；SELECT 结果本身不授予租约。
            int updated = jdbc.update("""
                UPDATE outbox SET status = 'CLAIMED', lease_owner = ?,
                    lease_until = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(3))
                WHERE event_id = ? AND
                """ + ELIGIBLE, instanceId, leaseSeconds, eventId);
            if (updated == 1) {
                claimed.add(jdbc.queryForObject("""
                    SELECT e.event_id, e.room_id, e.room_seq, e.schema_version, e.occurred_at,
                           e.trace_id, o.attempts, o.lease_owner, o.lease_until
                    FROM outbox o JOIN room_event e ON e.event_id = o.event_id WHERE o.event_id = ?
                    """, (rs, row) -> new ClaimedEvent(
                        new OutboxNotification(rs.getString("event_id"), rs.getString("room_id"),
                            rs.getString("room_seq"), rs.getInt("schema_version"),
                            rs.getTimestamp("occurred_at").toInstant(), rs.getString("trace_id")),
                        rs.getInt("attempts"), rs.getString("lease_owner"),
                        rs.getTimestamp("lease_until").toInstant()), eventId));
            }
        }
        return claimed;
    }

    public void markPublished(String eventId) {
        jdbc.update(PUBLISHED, eventId);
    }

    public void markFailed(String eventId, int nextAttempts, Instant nextAttemptAt, String errorCode) {
        jdbc.update(FAILED, nextAttempts, Timestamp.from(nextAttemptAt), errorCode, eventId);
    }

    /** 发布器使用领取时的租约快照，拒绝旧持有者覆盖接管者的结果。 */
    public boolean markPublished(ClaimedEvent event) {
        return jdbc.update(PUBLISHED + LEASE_FENCE, event.notification().eventId(), event.leaseOwner(),
                Timestamp.from(event.leaseUntil())) == 1;
    }

    public boolean markFailed(ClaimedEvent event, int nextAttempts, Instant nextAttemptAt, String errorCode) {
        return jdbc.update(FAILED + LEASE_FENCE, nextAttempts, Timestamp.from(nextAttemptAt), errorCode,
                event.notification().eventId(), event.leaseOwner(), Timestamp.from(event.leaseUntil())) == 1;
    }

    public boolean isLeaseActive(ClaimedEvent event) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE event_id = ?" + LEASE_FENCE,
                Long.class, event.notification().eventId(), event.leaseOwner(),
                Timestamp.from(event.leaseUntil())) == 1;
    }

    public long countPendingAndClaimed() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE status IN ('PENDING', 'CLAIMED')", Long.class);
    }

    public double oldestPendingAgeSeconds() {
        return metricsSnapshot().oldestPendingAgeSeconds();
    }

    public OutboxMetricsSnapshot metricsSnapshot() {
        return jdbc.queryForObject("""
            SELECT COUNT(*), MIN(e.occurred_at), CURRENT_TIMESTAMP(3)
            FROM outbox o JOIN room_event e ON e.event_id = o.event_id
            WHERE o.status IN ('PENDING', 'CLAIMED')
            """, (rs, row) -> {
                Timestamp oldest = rs.getTimestamp(2);
                double age = oldest == null ? 0 : Math.max(0,
                        Duration.between(oldest.toInstant(), rs.getTimestamp(3).toInstant()).toMillis() / 1000.0);
                return new OutboxMetricsSnapshot(rs.getLong(1), age);
            });
    }

    public record ClaimedEvent(OutboxNotification notification, int attempts, String leaseOwner, Instant leaseUntil) {
    }
}
