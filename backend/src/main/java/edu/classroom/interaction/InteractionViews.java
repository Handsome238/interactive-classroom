package edu.classroom.interaction;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** A 的清理/快照与 D 的互动接口共用的数据投影；调用方先验证课堂访问权。 */
@Component
public class InteractionViews {
    public record Hand(String handId, String userId, String displayName, String state, Instant raisedAt, String queueSeq) {}
    public record Call(String callId, String roomId, String teacherId, String studentId, String state, String mediaMode,
                       int version, Instant expiresAt, boolean teacherConnected, boolean studentConnected, String handId) {}
    public record Message(String messageId, String callId, String senderId, String text, Instant sentAt, String roomSeq) {}
    private final JdbcTemplate jdbc;
    public InteractionViews(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Call call(String callId) {
        return jdbc.queryForObject("SELECT * FROM voice_call WHERE call_id=?", this::mapCall, callId);
    }

    public Call activeCall(UUID roomId, String userId) {
        return jdbc.query("SELECT * FROM voice_call WHERE room_id=? AND state IN ('INVITED','CONNECTING','ACTIVE') AND (teacher_id=? OR student_id=?)",
            this::mapCall, roomId.toString(), userId, userId).stream().findFirst().orElse(null);
    }

    public Call currentCall(UUID roomId) {
        return jdbc.query("SELECT * FROM voice_call WHERE active_room_id=?", this::mapCall, roomId.toString())
            .stream().findFirst().orElse(null);
    }

    public Call findCall(UUID roomId, UUID callId) {
        return jdbc.query("SELECT * FROM voice_call WHERE room_id=? AND call_id=?", this::mapCall, roomId.toString(), callId.toString())
            .stream().findFirst().orElse(null);
    }

    public List<Hand> hands(UUID roomId, String userId, boolean teacher) {
        String sql = "SELECT h.*,u.display_name FROM hand_raise h JOIN app_user u ON u.user_id=h.user_id WHERE h.room_id=? AND h.state='WAITING'";
        Object[] args = teacher ? new Object[]{roomId.toString()} : new Object[]{roomId.toString(), userId};
        if (!teacher) sql += " AND h.user_id=?";
        return jdbc.query(sql + " ORDER BY h.queue_seq,h.hand_id LIMIT 200", (r,n) -> new Hand(r.getString("hand_id"), r.getString("user_id"),
            r.getString("display_name"), r.getString("state"), r.getTimestamp("raised_at").toInstant(), r.getString("queue_seq")), args);
    }

    public List<Message> recentMessages(UUID roomId, String userId) {
        var rows = jdbc.query("SELECT m.* FROM call_message m JOIN voice_call c ON c.call_id=m.call_id WHERE c.room_id=? AND (c.teacher_id=? OR c.student_id=?) ORDER BY m.room_seq DESC,m.message_id DESC LIMIT 50",
            (r,n) -> new Message(r.getString("message_id"), r.getString("call_id"), r.getString("sender_id"), r.getString("text"),
                r.getTimestamp("sent_at").toInstant(), r.getString("room_seq")), roomId.toString(), userId, userId);
        Collections.reverse(rows); return rows;
    }

    private Call mapCall(ResultSet row, int index) throws SQLException {
        return new Call(row.getString("call_id"), row.getString("room_id"), row.getString("teacher_id"), row.getString("student_id"),
            row.getString("state"), row.getString("media_mode"), row.getInt("version"), row.getTimestamp("expires_at").toInstant(),
            row.getBoolean("teacher_connected"), row.getBoolean("student_connected"), row.getString("hand_id"));
    }
}
