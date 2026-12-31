package edu.classroom.realtime.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.infrastructure.messaging.MessagingConfiguration;
import edu.classroom.realtime.RealtimeDatabase;
import edu.classroom.realtime.TestClock;
import edu.classroom.realtime.api.RtcRabbitListener;
import edu.classroom.realtime.domain.GatewaySession;
import edu.classroom.realtime.domain.RtcSignal;
import edu.classroom.realtime.domain.WireEnvelope;
import edu.classroom.realtime.persistence.RtcCallRepository;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RtcSignalingRelayTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final TestClock clock = new TestClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private RealtimeDatabase db;
    private String callId;
    private String negotiation;
    private GatewaySession teacher;
    private GatewaySession student;
    private RabbitTemplate rabbitA;
    private RabbitTemplate rabbitB;
    private RtcSignalingRelay relayA;
    private RtcSignalingRelay relayB;
    private final List<WireEnvelope> receivedByTeacher = new ArrayList<>();
    private final List<WireEnvelope> receivedByStudent = new ArrayList<>();

    @BeforeEach
    void setUp() {
        db = new RealtimeDatabase();
        teacher = context(new SessionUser(db.ownerId, "教师", "TEACHER"));
        student = context(new SessionUser(UUID.randomUUID().toString(), "学生", "STUDENT"));
        db.jdbc.update("INSERT INTO membership VALUES (?, ?, 'JOINED')", db.roomId, student.user().userId());
        db.jdbc.execute("ALTER TABLE voice_call ADD state VARCHAR(16) DEFAULT 'CONNECTING'");
        db.jdbc.execute("ALTER TABLE voice_call ADD expires_at TIMESTAMP DEFAULT TIMESTAMPADD(SECOND,20,CURRENT_TIMESTAMP)");
        db.jdbc.execute("ALTER TABLE voice_call ADD media_mode VARCHAR(8) DEFAULT 'AUDIO'");
        callId = UUID.randomUUID().toString(); negotiation = UUID.randomUUID().toString();
        db.jdbc.update("INSERT INTO voice_call(call_id, room_id, teacher_id, student_id) VALUES (?, ?, ?, ?)",
                callId, db.roomId, teacher.user().userId(), student.user().userId());
        rabbitA = mock(RabbitTemplate.class); rabbitB = mock(RabbitTemplate.class);
        relayA = relay("app-a", "app-b", teacher, receivedByTeacher, rabbitA);
        relayB = relay("app-b", "app-a", student, receivedByStudent, rabbitB);
    }

    @AfterEach
    void closeMeters() { meters.close(); }

    @Test
    void offerAndAnswerCrossInstancesUsingServerSelectedParticipants() throws Exception {
        relayA.relay(teacher, db.roomId, "rtc.offer", UUID.randomUUID().toString(), payload("test-offer"));
        var sent = ArgumentCaptor.forClass(Message.class);
        verify(rabbitA).send(eq(MessagingConfiguration.RTC), eq("app-b"), sent.capture());
        assertThat(sent.getValue().getMessageProperties().getExpiration()).isEqualTo("30000");
        RtcSignal signal = mapper.readValue(sent.getValue().getBody(), RtcSignal.class);
        assertThat(signal.senderId()).isEqualTo(teacher.user().userId());
        assertThat(signal.receiverId()).isEqualTo(student.user().userId());
        relayB.receive(signal);
        assertThat(receivedByStudent).hasSize(1);
        assertThat(receivedByStudent.get(0).payload().path("senderId").asText()).isEqualTo(teacher.user().userId());
        assertThat(receivedByStudent.get(0).payload().path("sdp").asText()).isEqualTo("test-offer");
        relayB.relay(student, db.roomId, "rtc.answer", UUID.randomUUID().toString(), payload("test-answer"));
        verify(rabbitB).send(eq(MessagingConfiguration.RTC), eq("app-a"), sent.capture());
        relayA.receive(mapper.readValue(sent.getValue().getBody(), RtcSignal.class));
        assertThat(receivedByTeacher).hasSize(1);
    }

    @Test
    void clientCannotSpecifyAReceiverOrSendTeacherOnlyOfferAsAStudent() {
        var forged = payload("test"); forged.put("receiverId", UUID.randomUUID().toString());
        expectError(() -> relayA.relay(teacher, db.roomId, "rtc.offer", UUID.randomUUID().toString(), forged), ErrorCode.VALIDATION_FAILED);
        expectError(() -> relayB.relay(student, db.roomId, "rtc.offer", UUID.randomUUID().toString(), payload("test")), ErrorCode.CALL_FORBIDDEN);
        expectError(() -> relayB.relay(student, db.roomId, "rtc.answer", UUID.randomUUID().toString(), payload("test")), ErrorCode.CALL_STATE_INVALID);
        verifyNoInteractions(rabbitA, rabbitB);
    }

    @Test
    void joinedBystanderCannotSendParticipantSignals() {
        var bystander = context(new SessionUser(UUID.randomUUID().toString(), "旁听学生", "STUDENT"));
        db.jdbc.update("INSERT INTO membership VALUES (?, ?, 'JOINED')", db.roomId, bystander.user().userId());
        expectError(() -> relayB.relay(bystander, db.roomId, "rtc.answer", UUID.randomUUID().toString(), payload("test")),
                ErrorCode.CALL_FORBIDDEN);
        assertThat(receivedByTeacher).isEmpty();
        verifyNoInteractions(rabbitA, rabbitB);
    }

    @Test
    void connectingDeadlineRejectsLateOfferEvenBeforeTheTimeoutJobRuns() {
        db.jdbc.update("UPDATE voice_call SET expires_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP)");
        expectError(() -> relayA.relay(teacher, db.roomId, "rtc.offer", UUID.randomUUID().toString(), payload("late")),
                ErrorCode.CALL_STATE_INVALID);
        verifyNoInteractions(rabbitA);
        // 已经接通的通话不再受建立连接时的 20 秒截止时间约束。
        db.jdbc.update("UPDATE voice_call SET state='ACTIVE'");
        relayA.relay(teacher, db.roomId, "rtc.offer", UUID.randomUUID().toString(), payload("renegotiate"));
    }

    @Test
    void invalidCallStateTextModeStaleNegotiationAndForgedReceiverAreRejected() {
        relayA.relay(teacher, db.roomId, "rtc.offer", UUID.randomUUID().toString(), payload("test"));
        var forged = new RtcSignal(1, UUID.randomUUID().toString(), db.roomId, callId, teacher.user().userId(),
                UUID.randomUUID().toString(), "rtc.offer", negotiation, clock.instant().plusSeconds(30), mapper.createObjectNode().put("sdp", "test"));
        expectError(() -> relayB.receive(forged), ErrorCode.CALL_FORBIDDEN);
        db.jdbc.update("UPDATE voice_call SET media_mode = 'TEXT'");
        expectError(() -> relayA.relay(teacher, db.roomId, "rtc.offer", UUID.randomUUID().toString(), payload("test")), ErrorCode.CALL_STATE_INVALID);
        db.jdbc.update("UPDATE voice_call SET media_mode = 'AUDIO', state = 'ENDED'");
        expectError(() -> relayA.relay(teacher, db.roomId, "rtc.offer", UUID.randomUUID().toString(), payload("test")), ErrorCode.CALL_STATE_INVALID);
    }

    @Test
    void rtcRabbitListenerDropsExpiredSignalsAndRejectsMalformedJsonWithoutRequeue() throws Exception {
        var listener = new RtcRabbitListener(mapper, relayB);
        var channel = mock(Channel.class);
        var expired = new RtcSignal(1, UUID.randomUUID().toString(), db.roomId, callId, teacher.user().userId(),
                student.user().userId(), "rtc.offer", negotiation, clock.instant().minusSeconds(1), mapper.createObjectNode().put("sdp", "test"));
        listener.onMessage(new Message(mapper.writeValueAsBytes(expired), new MessageProperties()), channel, 1);
        verify(channel).basicAck(1, false);
        listener.onMessage(new Message(new byte[]{0}, new MessageProperties()), channel, 2);
        verify(channel).basicNack(2, false, false);
        assertThat(receivedByStudent).isEmpty();
    }

    private RtcSignalingRelay relay(String instance, String remote, GatewaySession localSession,
                                     List<WireEnvelope> received, RabbitTemplate rabbit) {
        var properties = new RealtimeProperties(); properties.setRedisEnabled(false);
        var redis = new RedisFallback(mock(StringRedisTemplate.class), properties, clock);
        var registry = new RealtimeConnectionRegistry(meters, instance);
        registry.register(new RealtimeConnectionRegistry.Peer(UUID.randomUUID().toString(), localSession,
                () -> db.roomId, received::add, code -> { }));
        var presence = mock(PresenceService.class);
        when(presence.instances(eq(db.roomId), anyString())).thenReturn(Set.of(remote));
        return new RtcSignalingRelay(new RtcCallRepository(db.jdbc), new RoomAccess(db.jdbc), new RtcNegotiationStore(redis, clock),
                new RateLimitService(redis, clock), presence, registry, rabbit, mapper, clock, instance);
    }

    private GatewaySession context(SessionUser user) { return new GatewaySession(UUID.randomUUID().toString(), user, clock.instant().plusSeconds(3600)); }
    private com.fasterxml.jackson.databind.node.ObjectNode payload(String sdp) {
        return mapper.valueToTree(Map.of("callId", callId, "negotiationId", negotiation, "sdp", sdp));
    }
    private void expectError(Runnable action, ErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.code()).isEqualTo(code));
    }
}
