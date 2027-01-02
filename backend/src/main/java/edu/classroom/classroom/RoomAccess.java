package edu.classroom.classroom;
import edu.classroom.identity.SessionUser;
import edu.classroom.shared.api.*;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
@Component
public class RoomAccess {
    private final JdbcTemplate jdbc;
    public RoomAccess(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public void requireTeacher(UUID roomId,SessionUser user) {
        String owner=owner(roomId);if(!owner.equals(user.userId()) || !user.role().equals("TEACHER")) throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    public void requireMember(UUID roomId,SessionUser user,boolean allowLeft) {
        var status = jdbc.query("""
                SELECT c.owner_id,m.state FROM classroom c LEFT JOIN membership m
                  ON m.room_id=c.room_id AND m.user_id=?
                WHERE c.room_id=?
                """, (r,n) -> {
            if ("TEACHER".equals(user.role())) return user.userId().equals(r.getString(1));
            String state = r.getString(2);
            return "STUDENT".equals(user.role()) && ("JOINED".equals(state) || allowLeft && "LEFT".equals(state));
        }, user.userId(), roomId.toString());
        if (status.isEmpty()) throw new BusinessException(ErrorCode.ROOM_NOT_FOUND);
        if (!status.get(0)) throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    private String owner(UUID roomId) {
        var owners=jdbc.query("SELECT owner_id FROM classroom WHERE room_id=?",(r,n)->r.getString(1),roomId.toString());
        return owners.stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.ROOM_NOT_FOUND));
    }
}
