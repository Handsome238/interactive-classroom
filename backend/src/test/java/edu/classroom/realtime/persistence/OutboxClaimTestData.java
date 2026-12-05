package edu.classroom.realtime.persistence;

import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Cleanup is confined to the dedicated claim fixture; production claiming remains global. */
public final class OutboxClaimTestData {
    private OutboxClaimTestData() { }

    public static void cleanLegacyRooms(JdbcTemplate jdbc) {
        // The old timestamp alone is insufficient: also require the test-only owner and room shape.
        var rooms = jdbc.queryForList("""
            SELECT DISTINCT c.room_id FROM classroom c
            JOIN app_user u ON u.user_id=c.owner_id
            JOIN room_event e ON e.room_id=c.room_id JOIN outbox o ON o.event_id=e.event_id
            WHERE o.next_attempt_at < '2020-01-01 00:00:00.000'
              AND c.title IN ('原始课堂', 'realtime-outbox-claim-it')
              AND u.password_hash='test-only-unused-hash' AND u.username=u.user_id AND u.role='TEACHER'
              AND NOT EXISTS (SELECT 1 FROM membership m WHERE m.room_id=c.room_id)
              AND NOT EXISTS (SELECT 1 FROM question_round r WHERE r.room_id=c.room_id)
              AND NOT EXISTS (SELECT 1 FROM room_event other WHERE other.room_id=c.room_id AND other.event_type<>'ROOM_UPDATED')
            """, String.class);
        rooms.forEach(room -> cleanRoom(jdbc, room));
    }

    public static void cleanRoom(JdbcTemplate jdbc, String room) {
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        transactions.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM outbox WHERE event_id IN (SELECT event_id FROM room_event WHERE room_id=?)", room);
            jdbc.update("DELETE FROM room_event WHERE room_id=?", room);
            jdbc.update("DELETE FROM room_snapshot WHERE room_id=?", room);
            jdbc.update("DELETE FROM classroom_writer WHERE room_id=?", room);
            jdbc.update("DELETE FROM classroom WHERE room_id=?", room);
        });
    }
}
