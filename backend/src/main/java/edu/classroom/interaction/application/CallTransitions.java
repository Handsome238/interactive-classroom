package edu.classroom.interaction.application;

import edu.classroom.interaction.InteractionViews;
import edu.classroom.interaction.InteractionViews.Call;
import edu.classroom.interaction.domain.CallState;
import edu.classroom.interaction.persistence.InteractionRepository;
import edu.classroom.shared.event.EventAppender;
import edu.classroom.shared.event.EventType;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CallTransitions {
    private final ClassroomWriter writer;
    private final InteractionRepository repository;
    private final InteractionViews views;
    private final EventAppender events;

    public CallTransitions(ClassroomWriter writer, InteractionRepository repository, InteractionViews views, EventAppender events) {
        this.writer = writer;
        this.repository = repository;
        this.views = views;
        this.events = events;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void expireRoom(UUID roomId) {
        reconcile(roomId, writer.lock(roomId));
    }

    // 由已取得课堂写锁的请求或超时任务调用，因此两节点只会提交一次状态变更。
    public Call reconcile(UUID roomId, Instant now) {
        Call call = views.currentCall(roomId);
        if (call == null || now.isBefore(call.expiresAt())) return call;
        return switch (CallState.valueOf(call.state())) {
            case INVITED -> {
                change(roomId, call, CallState.EXPIRED, call.mediaMode(), call.expiresAt(), false, false);
                yield null;
            }
            case CONNECTING -> switchToText(roomId, call);
            default -> call;
        };
    }

    public Call switchToText(UUID roomId, Call call) {
        return change(roomId, call, CallState.ACTIVE, "TEXT", call.expiresAt(), false, false);
    }

    public Call change(UUID roomId, Call call, CallState state, String mediaMode, Instant expiresAt,
                       boolean teacherConnected, boolean studentConnected) {
        repository.transition(call, state, mediaMode, expiresAt, teacherConnected, studentConnected);
        return publish(roomId, call.callId());
    }

    public Call publish(UUID roomId, String callId) {
        Call updated = views.call(callId);
        events.append(roomId, EventType.CALL_CHANGED, Map.of("call", updated));
        return updated;
    }
}
