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
        if(owner(roomId).equals(user.userId()) && user.role().equals("TEACHER")) return;
        if(!user.role().equals("STUDENT")) throw new BusinessException(ErrorCode.FORBIDDEN);
        var states=jdbc.query("SELECT state FROM membership WHERE room_id=? AND user_id=?",(r,n)->r.getString(1),roomId.toString(),user.userId());
        if(states.isEmpty() || states.get(0).equals("KICKED") || (!allowLeft && !states.get(0).equals("JOINED"))) throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    private String owner(UUID roomId) {
        var owners=jdbc.query("SELECT owner_id FROM classroom WHERE room_id=?",(r,n)->r.getString(1),roomId.toString());
        return owners.stream().findFirst().orElseThrow(()->new BusinessException(ErrorCode.ROOM_NOT_FOUND));
    }
}
