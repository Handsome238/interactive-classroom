package edu.classroom.realtime.application;

import edu.classroom.realtime.domain.SessionRevoked;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.session.events.SessionDestroyedEvent;
import org.springframework.stereotype.Component;

@Component
public class RoomSessionRevoker {
    private final RealtimeConnectionRegistry connections;

    public RoomSessionRevoker(RealtimeConnectionRegistry connections) {
        this.connections = connections;
    }

    @EventListener
    public void onSessionRevoked(SessionRevoked event) { revokeSession(event.sessionId()); }

    @EventListener
    public void onSessionDestroyed(SessionDestroyedEvent event) { revokeSession(event.getSessionId()); }

    public void revokeSession(String sessionId) {
        connections.peers().stream().filter(peer -> sessionId.equals(peer.session().sessionId()))
                .forEach(peer -> peer.close().accept(4401));
    }

    /** A 模块在成员撤权事务提交后调用。 */
    public void revokeRoomUser(UUID roomId, String userId) {
        connections.peers().stream().filter(peer -> roomId.toString().equals(peer.roomId().get())
                && userId.equals(peer.session().user().userId())).forEach(peer -> peer.close().accept(4403));
    }
}
