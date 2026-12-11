package edu.classroom.interaction.persistence;

import edu.classroom.interaction.InteractionViews.Call;
import edu.classroom.interaction.domain.CallState;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class InteractionRepository {
    private final JdbcTemplate jdbc;

    public InteractionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isJoinedStudent(UUID roomId, String userId) {
        return !jdbc.query("""
            SELECT 1 FROM membership m JOIN app_user u ON m.user_id=u.user_id
            WHERE m.room_id=? AND m.user_id=? AND m.state='JOINED' AND u.role='STUDENT'
            """, (row, index) -> row.getInt(1), roomId.toString(), userId).isEmpty();
    }

    public void insertHand(String handId, UUID roomId, String userId, Instant raisedAt, long seq) {
        jdbc.update("INSERT INTO hand_raise(hand_id,room_id,user_id,state,raised_at,queue_seq) VALUES(?,?,?,'WAITING',?,?)",
            handId, roomId.toString(), userId, Timestamp.from(raisedAt), seq);
    }

    public void cancelHand(String handId) {
        jdbc.update("UPDATE hand_raise SET state='CANCELLED' WHERE hand_id=? AND state='WAITING'", handId);
    }

    public void selectHand(String handId) {
        jdbc.update("UPDATE hand_raise SET state='SELECTED' WHERE hand_id=? AND state='WAITING'", handId);
    }

    public void insertCall(String callId, UUID roomId, String teacherId, String studentId, String handId, Instant expiresAt) {
        jdbc.update("""
            INSERT INTO voice_call(call_id,room_id,teacher_id,student_id,hand_id,state,expires_at)
            VALUES(?,?,?,?,?,'INVITED',?)
            """, callId, roomId.toString(), teacherId, studentId, handId, Timestamp.from(expiresAt));
    }

    public void transition(Call call, CallState state, String mediaMode, Instant expiresAt,
                           boolean teacherConnected, boolean studentConnected) {
        jdbc.update("""
            UPDATE voice_call SET state=?,media_mode=?,expires_at=?,teacher_connected=?,student_connected=?,version=version+1
            WHERE call_id=?
            """, state.name(), mediaMode, Timestamp.from(expiresAt), teacherConnected, studentConnected, call.callId());
        if (!state.isCurrent() && call.handId() != null) {
            jdbc.update("UPDATE hand_raise SET state='DONE' WHERE hand_id=? AND state='SELECTED'", call.handId());
        }
    }

    public void insertMessage(String messageId, UUID callId, String userId, String text, Instant sentAt, long seq) {
        jdbc.update("INSERT INTO call_message(message_id,call_id,sender_id,text,sent_at,room_seq) VALUES(?,?,?,?,?,?)",
            messageId, callId.toString(), userId, text, Timestamp.from(sentAt), seq);
    }

    public List<UUID> dueRooms(int limit) {
        return jdbc.query("""
            SELECT room_id FROM voice_call
            WHERE state IN ('INVITED','CONNECTING') AND expires_at<=CURRENT_TIMESTAMP(3)
            ORDER BY expires_at,call_id LIMIT ?
            """, (row, index) -> UUID.fromString(row.getString(1)), limit);
    }
}
