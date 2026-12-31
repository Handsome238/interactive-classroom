package edu.classroom.realtime.persistence;

import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RtcCallRepository {
    private final JdbcTemplate jdbc;

    public RtcCallRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Call find(String roomId, String callId) {
        return jdbc.query("""
            SELECT teacher_id, student_id, state, media_mode,
                   (state='CONNECTING' AND expires_at<=CURRENT_TIMESTAMP(3)) AS expired
            FROM voice_call WHERE room_id = ? AND call_id = ?
            """, (rs, row) -> new Call(rs.getString("teacher_id"), rs.getString("student_id"),
                rs.getString("state"), rs.getString("media_mode"), rs.getBoolean("expired")), roomId, callId).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.CALL_FORBIDDEN));
    }

    public record Call(String teacherId, String studentId, String state, String mediaMode, boolean expired) {
        public String receiver(String sender) {
            if (teacherId.equals(sender)) { return studentId; }
            if (studentId.equals(sender)) { return teacherId; }
            throw new BusinessException(ErrorCode.CALL_FORBIDDEN);
        }
    }
}
