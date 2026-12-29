package edu.classroom.interaction.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.classroom.RoomModels.State;
import edu.classroom.classroom.RoomRepository;
import edu.classroom.identity.SessionUser;
import edu.classroom.interaction.InteractionViews;
import edu.classroom.interaction.InteractionViews.Call;
import edu.classroom.interaction.InteractionViews.Hand;
import edu.classroom.interaction.InteractionViews.Message;
import edu.classroom.interaction.domain.CallState;
import edu.classroom.interaction.domain.InteractionModels.CallAction;
import edu.classroom.interaction.domain.InteractionModels.CallCreate;
import edu.classroom.interaction.domain.InteractionModels.HandList;
import edu.classroom.interaction.domain.InteractionModels.MaybeCall;
import edu.classroom.interaction.domain.InteractionModels.RtcConfig;
import edu.classroom.interaction.domain.InteractionModels.TextMessageInput;
import edu.classroom.interaction.persistence.InteractionRepository;
import edu.classroom.realtime.application.RateLimitService;
import edu.classroom.realtime.domain.RateLimitScenario;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import edu.classroom.shared.event.EventAppender;
import edu.classroom.shared.event.EventType;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import edu.classroom.shared.idempotency.IdempotencyExecutor.Result;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InteractionService {
    public record Creation(Result result, boolean created) {}

    private final RoomAccess access;
    private final RoomRepository rooms;
    private final ClassroomWriter writer;
    private final IdempotencyExecutor idempotency;
    private final EventAppender events;
    private final InteractionViews views;
    private final InteractionRepository repository;
    private final CallTransitions transitions;
    private final RtcCredentials credentials;
    private final RateLimitService limits;
    private final ObjectMapper mapper;

    public InteractionService(RoomAccess access, RoomRepository rooms, ClassroomWriter writer, IdempotencyExecutor idempotency,
                              EventAppender events, InteractionViews views, InteractionRepository repository,
                              CallTransitions transitions, RtcCredentials credentials, RateLimitService limits, ObjectMapper mapper) {
        this.access = access;
        this.rooms = rooms;
        this.writer = writer;
        this.idempotency = idempotency;
        this.events = events;
        this.views = views;
        this.repository = repository;
        this.transitions = transitions;
        this.credentials = credentials;
        this.limits = limits;
        this.mapper = mapper;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Creation raiseHand(UUID roomId, SessionUser student, UUID key) {
        Instant now = lockMember(roomId, student);
        Hand existing = waitingHand(roomId, student.userId());
        var result = apply(student, "POST", path(roomId, "/hands"), key, mapper.createObjectNode(), () -> {
            limits.acquire(RateLimitScenario.HAND_ACTION, student.userId());
            requireRunning(roomId);
            if (existing != null) return existing;
            String handId = UUID.randomUUID().toString();
            var receipt = events.appendSequenced(roomId, EventType.HAND_RAISED, seq -> {
                repository.insertHand(handId, roomId, student.userId(), now, seq);
                return Map.of("hand", new Hand(handId, student.userId(), student.displayName(), "WAITING", now, Long.toString(seq)));
            });
            return new Hand(handId, student.userId(), student.displayName(), "WAITING", now, receipt.roomSeq());
        });
        return new Creation(result, existing == null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result cancelHand(UUID roomId, SessionUser student, UUID key) {
        lockMember(roomId, student);
        return apply(student, "DELETE", path(roomId, "/hands/me"), key, mapper.createObjectNode(), () -> {
            limits.acquire(RateLimitScenario.HAND_ACTION, student.userId());
            Hand hand = waitingHand(roomId, student.userId());
            if (hand != null) {
                repository.cancelHand(hand.handId());
                events.append(roomId, EventType.HAND_CANCELLED, Map.of("handId", hand.handId(), "userId", student.userId()));
            }
            return Map.of();
        });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public HandList hands(UUID roomId, SessionUser user) {
        access.requireMember(roomId, user, false);
        return new HandList(views.hands(roomId, user.userId(), "TEACHER".equals(user.role())));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Creation invite(UUID roomId, SessionUser teacher, UUID key, CallCreate input) {
        access.requireTeacher(roomId, teacher);
        Instant now = writer.lock(roomId);
        access.requireTeacher(roomId, teacher);
        String studentId = UUID.fromString(input.studentId()).toString();
        String handId = input.handId() == null ? null : UUID.fromString(input.handId()).toString();
        Call existing = transitions.reconcile(roomId, now);
        var result = apply(teacher, "POST", path(roomId, "/calls"), key, mapper.valueToTree(new CallCreate(studentId, handId)), () -> {
            requireRunning(roomId);
            if (!repository.isJoinedStudent(roomId, studentId)) throw new BusinessException(ErrorCode.MEMBER_NOT_FOUND);
            if (existing != null) {
                if ("INVITED".equals(existing.state()) && studentId.equals(existing.studentId())
                    && (handId == null || handId.equals(existing.handId()))) return existing;
                throw new BusinessException(ErrorCode.CALL_BUSY);
            }
            // 从名单点名也要消费该学生的等待项，通话事件携带相同的 handId 供回放移除。
            Hand waiting = waitingHand(roomId, studentId);
            String selected = waiting == null ? null : waiting.handId();
            if (handId != null && !handId.equals(selected)) throw new BusinessException(ErrorCode.NOT_FOUND);
            if (selected != null) repository.selectHand(selected);
            String callId = UUID.randomUUID().toString();
            repository.insertCall(callId, roomId, teacher.userId(), studentId, selected, now.plusSeconds(30));
            return transitions.publish(roomId, callId);
        });
        return new Creation(result, existing == null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MaybeCall currentCall(UUID roomId, SessionUser user) {
        access.requireMember(roomId, user, false);
        return new MaybeCall(views.activeCall(roomId, user.userId()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result changeCall(UUID roomId, UUID callId, SessionUser user, UUID key, CallAction input) {
        Instant now = lockMember(roomId, user);
        requireParticipant(roomId, callId, user);
        return apply(user, "PATCH", path(roomId, "/calls/" + callId), key, mapper.valueToTree(input), () -> {
            transitions.reconcile(roomId, now);
            Call call = requireParticipant(roomId, callId, user);
            if (!CallState.valueOf(call.state()).isCurrent()) throw new BusinessException(ErrorCode.CALL_STATE_INVALID);
            if (call.version() != input.expectedVersion()) throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            return change(roomId, call, user, input, now);
        });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RtcConfig rtcConfig(UUID roomId, UUID callId, SessionUser user) {
        access.requireMember(roomId, user, false);
        Call call = requireParticipant(roomId, callId, user);
        var state = CallState.valueOf(call.state());
        Instant now = rooms.now();
        if (!"AUDIO".equals(call.mediaMode()) || !state.allowsAudio()
            || (state.usesDeadline() && !now.isBefore(call.expiresAt()))) {
            throw new BusinessException(ErrorCode.CALL_STATE_INVALID);
        }
        return credentials.issue(now, user.userId(), call.teacherId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result sendMessage(UUID roomId, UUID callId, SessionUser user, UUID key, TextMessageInput input) {
        Instant now = lockMember(roomId, user);
        requireParticipant(roomId, callId, user);
        return apply(user, "POST", path(roomId, "/calls/" + callId + "/messages"), key, mapper.valueToTree(input), () -> {
            transitions.reconcile(roomId, now);
            Call call = requireParticipant(roomId, callId, user);
            if (!CallState.valueOf(call.state()).isCurrent()) throw new BusinessException(ErrorCode.CALL_STATE_INVALID);
            limits.acquire(RateLimitScenario.CALL_MESSAGE, user.userId());
            String messageId = UUID.randomUUID().toString();
            var receipt = events.appendSequenced(roomId, EventType.CALL_TEXT, seq -> {
                repository.insertMessage(messageId, callId, user.userId(), input.text(), now, seq);
                return Map.of("message", new Message(messageId, call.callId(), user.userId(), input.text(), now, Long.toString(seq)));
            });
            return new Message(messageId, call.callId(), user.userId(), input.text(), now, receipt.roomSeq());
        });
    }

    private Call change(UUID roomId, Call call, SessionUser user, CallAction input, Instant now) {
        var state = CallState.valueOf(call.state());
        return switch (input.action()) {
            case ACCEPT -> {
                requireInvitedStudent(call, user);
                yield transitions.change(roomId, call, CallState.CONNECTING, "AUDIO", now.plusSeconds(20), false, false);
            }
            case DECLINE -> {
                requireInvitedStudent(call, user);
                yield transitions.change(roomId, call, CallState.DECLINED, call.mediaMode(), call.expiresAt(), false, false);
            }
            case CONNECTED -> {
                if (!state.allowsAudio() || !"AUDIO".equals(call.mediaMode())) throw new BusinessException(ErrorCode.CALL_STATE_INVALID);
                boolean teacher = call.teacherId().equals(user.userId());
                if (teacher ? call.teacherConnected() : call.studentConnected()) yield call;
                boolean teacherConnected = teacher || call.teacherConnected();
                boolean studentConnected = !teacher || call.studentConnected();
                var next = teacherConnected && studentConnected ? CallState.ACTIVE : CallState.CONNECTING;
                yield transitions.change(roomId, call, next, "AUDIO", call.expiresAt(), teacherConnected, studentConnected);
            }
            case SWITCH_TO_TEXT -> {
                if (!state.allowsAudio()) throw new BusinessException(ErrorCode.CALL_STATE_INVALID);
                yield "TEXT".equals(call.mediaMode()) ? call : transitions.switchToText(roomId, call);
            }
            case END -> transitions.change(roomId, call, CallState.ENDED, call.mediaMode(), call.expiresAt(), false, false);
        };
    }

    private static void requireInvitedStudent(Call call, SessionUser user) {
        if (!call.studentId().equals(user.userId())) throw new BusinessException(ErrorCode.CALL_FORBIDDEN);
        if (!"INVITED".equals(call.state())) throw new BusinessException(ErrorCode.CALL_STATE_INVALID);
    }

    private Call requireParticipant(UUID roomId, UUID callId, SessionUser user) {
        Call call = views.findCall(roomId, callId);
        if (call == null || (!call.teacherId().equals(user.userId()) && !call.studentId().equals(user.userId()))) {
            throw new BusinessException(ErrorCode.CALL_FORBIDDEN);
        }
        return call;
    }

    private Hand waitingHand(UUID roomId, String userId) {
        return views.hands(roomId, userId, false).stream().findFirst().orElse(null);
    }

    private void requireRunning(UUID roomId) {
        if (rooms.find(roomId).state() != State.RUNNING) throw new BusinessException(ErrorCode.ROOM_STATE_INVALID);
    }

    private Instant lockMember(UUID roomId, SessionUser user) {
        access.requireMember(roomId, user, false);
        Instant now = writer.lock(roomId);
        access.requireMember(roomId, user, false);
        return now;
    }

    private Result apply(SessionUser user, String method, String path, UUID key, JsonNode body, Supplier<?> command) {
        return idempotency.execute(UUID.fromString(user.userId()), method, path, key, body, command);
    }

    private static String path(UUID roomId, String resource) {
        return "/api/v1/rooms/" + roomId + resource;
    }
}
