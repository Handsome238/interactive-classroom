package edu.classroom.interaction;

import edu.classroom.shared.event.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** 必须已持有课堂写锁。课堂/成员服务只通过这个入口收尾 D 模块的互动状态。 */
@Service
public class InteractionCleanup {
    private final JdbcTemplate jdbc;
    private final EventAppender events;
    private final InteractionViews views;
    public InteractionCleanup(JdbcTemplate jdbc, EventAppender events, InteractionViews views) {
        this.jdbc = jdbc; this.events = events; this.views = views;
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public void forMember(UUID roomId, String userId) { clean(roomId, userId); }

    @Transactional(propagation=Propagation.MANDATORY)
    public void forRoom(UUID roomId) { clean(roomId, null); }

    private void clean(UUID roomId, String userId) {
        String handScope = userId == null ? "" : " AND user_id=?";
        Object[] args = userId == null ? new Object[]{roomId.toString()} : new Object[]{roomId.toString(), userId};
        var waiting = jdbc.query("SELECT hand_id,user_id FROM hand_raise WHERE room_id=? AND state='WAITING'" + handScope + " ORDER BY queue_seq,hand_id FOR UPDATE",
            (r,n) -> Map.of("handId", r.getString("hand_id"), "userId", r.getString("user_id")), args);
        for (var hand : waiting) {
            jdbc.update("UPDATE hand_raise SET state='CANCELLED' WHERE hand_id=?", hand.get("handId"));
            events.append(roomId, EventType.HAND_CANCELLED, hand);
        }
        String callScope = userId == null ? "" : " AND student_id=?";
        var calls = jdbc.query("SELECT call_id,hand_id FROM voice_call WHERE room_id=? AND state IN ('INVITED','CONNECTING','ACTIVE')" + callScope + " FOR UPDATE",
            (r,n) -> new String[]{r.getString("call_id"), r.getString("hand_id")}, args);
        for (var call : calls) {
            jdbc.update("UPDATE voice_call SET state='ENDED',version=version+1 WHERE call_id=?", call[0]);
            if (call[1] != null) jdbc.update("UPDATE hand_raise SET state='DONE' WHERE hand_id=? AND state='SELECTED'", call[1]);
            events.append(roomId, EventType.CALL_CHANGED, Map.of("call", views.call(call[0])));
        }
    }
}
