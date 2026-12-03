package edu.classroom.realtime;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import edu.classroom.shared.event.EventType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 每个测试使用独立的 MySQL 模式 H2 数据库。 */
public final class RealtimeDatabase {
    public final DriverManagerDataSource dataSource;
    public final JdbcTemplate jdbc;
    public final String roomId = UUID.randomUUID().toString();
    public final String ownerId = UUID.randomUUID().toString();

    public RealtimeDatabase() {
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:realtime_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE classroom (room_id CHAR(36) PRIMARY KEY, owner_id CHAR(36) NOT NULL)");
        jdbc.execute("""
            CREATE TABLE classroom_writer (
                room_id CHAR(36) PRIMARY KEY REFERENCES classroom(room_id), last_seq BIGINT NOT NULL DEFAULT 0)
            """);
        jdbc.execute("""
            CREATE TABLE room_event (
                event_id CHAR(36) PRIMARY KEY, room_id CHAR(36) NOT NULL REFERENCES classroom(room_id),
                room_seq BIGINT NOT NULL, event_type VARCHAR(32) NOT NULL, payload JSON NOT NULL,
                schema_version INT NOT NULL DEFAULT 1, occurred_at TIMESTAMP(3) NOT NULL,
                trace_id CHAR(36) NOT NULL, UNIQUE (room_id, room_seq))
            """);
        jdbc.execute("""
            CREATE TABLE outbox (
                event_id CHAR(36) PRIMARY KEY REFERENCES room_event(event_id),
                status VARCHAR(16) NOT NULL DEFAULT 'PENDING', attempts INT NOT NULL DEFAULT 0,
                lease_owner VARCHAR(64), lease_until TIMESTAMP(3), next_attempt_at TIMESTAMP(3) NOT NULL,
                published_at TIMESTAMP(3), last_error_code VARCHAR(64),
                CHECK (status IN ('PENDING', 'CLAIMED', 'PUBLISHED')))
            """);
        jdbc.execute("""
            CREATE TABLE membership (room_id CHAR(36) NOT NULL, user_id CHAR(36) NOT NULL,
                state VARCHAR(16) NOT NULL, PRIMARY KEY (room_id, user_id))
            """);
        jdbc.execute("""
            CREATE TABLE round_eligibility (round_id CHAR(36) NOT NULL, user_id CHAR(36) NOT NULL,
                option_order JSON NOT NULL, PRIMARY KEY (round_id, user_id))
            """);
        jdbc.execute("""
            CREATE TABLE voice_call (call_id CHAR(36) PRIMARY KEY, room_id CHAR(36) NOT NULL,
                teacher_id CHAR(36) NOT NULL, student_id CHAR(36) NOT NULL)
            """);
        createRoom(roomId, 0);
    }

    public void createRoom(String room, long lastSeq) {
        jdbc.update("INSERT INTO classroom(room_id, owner_id) VALUES (?, ?)", room, ownerId);
        jdbc.update("INSERT INTO classroom_writer(room_id, last_seq) VALUES (?, ?)", room, lastSeq);
    }

    public String addEvent(long seq, Instant occurredAt) {
        String eventId = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO room_event(event_id, room_id, room_seq, event_type, payload, schema_version, occurred_at, trace_id)
            VALUES (?, ?, ?, 'ANSWER_ACCEPTED', ?, 1, ?, ?)
            """, eventId, roomId, seq, "{\"answer\":\"private-answer-body\"}", Timestamp.from(occurredAt), UUID.randomUUID().toString());
        jdbc.update("INSERT INTO outbox(event_id, next_attempt_at) VALUES (?, ?)", eventId, Timestamp.from(occurredAt));
        jdbc.update("UPDATE classroom_writer SET last_seq = GREATEST(last_seq, ?) WHERE room_id = ?", seq, roomId);
        return eventId;
    }

    public String status(String eventId) {
        return jdbc.queryForObject("SELECT status FROM outbox WHERE event_id = ?", String.class, eventId);
    }

    public void addRawEvent(long seq, EventType type, String payload) {
        jdbc.update("""
            INSERT INTO room_event(event_id, room_id, room_seq, event_type, payload, schema_version, occurred_at, trace_id)
            VALUES (?, ?, ?, ?, ? FORMAT JSON, 1, CURRENT_TIMESTAMP(3), ?)
            """, UUID.randomUUID().toString(), roomId, seq, type.name(), payload, UUID.randomUUID().toString());
        jdbc.update("UPDATE classroom_writer SET last_seq = GREATEST(last_seq, ?) WHERE room_id = ?", seq, roomId);
    }

    public void makeDue(String eventId) {
        jdbc.update("UPDATE outbox SET next_attempt_at = TIMESTAMPADD(SECOND, -1, CURRENT_TIMESTAMP(3)) WHERE event_id = ?", eventId);
    }
}
