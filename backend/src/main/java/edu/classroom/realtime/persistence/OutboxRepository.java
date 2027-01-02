package edu.classroom.realtime.persistence;

import edu.classroom.realtime.domain.OutboxMetricsSnapshot;
import edu.classroom.realtime.domain.OutboxNotification;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import org.springframework.transaction.annotation.Isolation;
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
    private static final String PUBLISH_SET = """
        UPDATE outbox SET status = 'PUBLISHED', published_at = CURRENT_TIMESTAMP(3),
            lease_owner = NULL, lease_until = NULL, last_error_code = NULL
        """;
    private static final String PUBLISHED = PUBLISH_SET + " WHERE event_id = ?";
    private static final String FAILED = """
        UPDATE outbox SET status = 'PENDING', attempts = ?, next_attempt_at = ?,
            lease_owner = NULL, lease_until = NULL, last_error_code = ? WHERE event_id = ?
        """;
    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 同一批领取共用租约时间。跳过另一节点已锁定的记录，领取事务不跨越网络发送。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ClaimedEvent> claimBatch(String instanceId, int limit, int leaseSeconds) {
        if (limit < 1 || leaseSeconds < 1) {
            throw new IllegalArgumentException("Batch size and lease must be positive");
        }
        // 先限定队首，再按主键加锁。直接对排序查询 SKIP LOCKED 时，MySQL 可能在排序前
        // 锁住 LIMIT 之外的行，导致并发实例越过仍待领取的旧消息。
        var candidates = jdbc.queryForList("SELECT event_id FROM outbox WHERE " + ELIGIBLE
                + " ORDER BY next_attempt_at, event_id LIMIT ?", String.class, limit);
        if (candidates.isEmpty()) return List.of();
        String keys = String.join(",", Collections.nCopies(candidates.size(), "?"));
        var ids = jdbc.queryForList("SELECT event_id FROM outbox WHERE event_id IN (" + keys + ") AND "
                + ELIGIBLE + " ORDER BY event_id FOR UPDATE SKIP LOCKED", String.class, candidates.toArray());
        if (ids.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        var args = new ArrayList<Object>();
        args.add(instanceId);
        args.add(leaseSeconds);
        args.addAll(ids);
        int updated = jdbc.update("""
                UPDATE outbox SET status='CLAIMED', lease_owner=?,
                    lease_until=TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(3))
                WHERE event_id IN (%s) AND
                """.formatted(placeholders) + ELIGIBLE, args.toArray());
        if (updated == 0) return List.of();
        // 每间教室先发本批最高序号。网关会按升序补齐中间事件，较低序号的通知无需逐次唤醒全班。
        var claimed = new ArrayList<Object>();
        claimed.add(instanceId);
        claimed.addAll(ids);
        return jdbc.query("""
                SELECT e.event_id, e.room_id, e.room_seq, e.schema_version, e.occurred_at,
                       e.trace_id, o.attempts, o.lease_owner, o.lease_until
                FROM outbox o JOIN room_event e ON e.event_id=o.event_id
                WHERE o.lease_owner=? AND o.event_id IN (%s)
                  AND o.status='CLAIMED' AND o.lease_until>CURRENT_TIMESTAMP(3)
                ORDER BY e.room_id, e.room_seq DESC
                """.formatted(placeholders), (rs, row) -> new ClaimedEvent(
                new OutboxNotification(rs.getString("event_id"), rs.getString("room_id"),
                        rs.getString("room_seq"), rs.getInt("schema_version"),
                        rs.getTimestamp("occurred_at").toInstant(), rs.getString("trace_id")),
                rs.getInt("attempts"), rs.getString("lease_owner"),
                rs.getTimestamp("lease_until").toInstant()), claimed.toArray());
    }

    /** 仅合并本批收到肯定确认的事件。已过期或被接管的租约不能写回。 */
    public void markConfirmed(List<ClaimedEvent> confirmed) {
        if (confirmed.isEmpty()) return;
        var lease = confirmed.get(0);
        var args = new ArrayList<Object>();
        for (var event : confirmed) {
            if (!lease.leaseOwner().equals(event.leaseOwner()) || !lease.leaseUntil().equals(event.leaseUntil())) {
                throw new IllegalArgumentException("Mixed outbox leases");
            }
            args.add(event.notification().eventId());
        }
        String ids = String.join(",", Collections.nCopies(args.size(), "?"));
        args.add(lease.leaseOwner());
        args.add(Timestamp.from(lease.leaseUntil()));
        jdbc.update(PUBLISH_SET + " WHERE event_id IN (" + ids + ")" + LEASE_FENCE, args.toArray());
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
