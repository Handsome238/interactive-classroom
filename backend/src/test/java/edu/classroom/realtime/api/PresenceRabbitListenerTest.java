package edu.classroom.realtime.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.RealtimeDatabase;
import edu.classroom.realtime.TestClock;
import edu.classroom.realtime.application.GatewaySessionVerifier;
import edu.classroom.realtime.application.PresenceMessagingConfiguration;
import edu.classroom.realtime.application.PresenceNotifier;
import edu.classroom.realtime.application.RealtimeConnectionRegistry;
import edu.classroom.realtime.domain.GatewaySession;
import edu.classroom.realtime.domain.PresenceNotification;
import edu.classroom.realtime.domain.WireEnvelope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PresenceRabbitListenerTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final TestClock clock = new TestClock();
    private final RealtimeDatabase db = new RealtimeDatabase();
    private final GatewaySessionVerifier sessions = mock(GatewaySessionVerifier.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final RoomAccess access = new RoomAccess(db.jdbc);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @AfterEach
    void closeMeters() { meters.close(); }

    @Test
    void broadcastsOnlineAndOfflineToLocalAndRemoteTeachersOnceWithoutPersistingEvents() throws Exception {
        when(sessions.valid(any())).thenReturn(true);
        var a = new RealtimeConnectionRegistry(meters, "app-a");
        var b = new RealtimeConnectionRegistry(meters, "app-b");
        var local = peer(b, db.roomId, db.ownerId, "TEACHER", true);
        var remote = peer(a, db.roomId, db.ownerId, "TEACHER", true);
        var student = peer(a, db.roomId, UUID.randomUUID().toString(), "STUDENT", true);
        var notifierA = new PresenceNotifier(rabbit, mapper, a, sessions, access, clock, "app-a");
        var notifierB = new PresenceNotifier(rabbit, mapper, b, sessions, access, clock, "app-b");
        var listenerA = new PresenceRabbitListener(mapper, notifierA);
        var listenerB = new PresenceRabbitListener(mapper, notifierB);
        var channel = mock(Channel.class);
        doAnswer(invocation -> {
            Message message = invocation.getArgument(2);
            assertThat(message.getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.NON_PERSISTENT);
            assertThat(message.getMessageProperties().getExpiration()).isEqualTo("15000");
            listenerA.onMessage(message, channel, 7);
            listenerB.onMessage(message, channel, 8);
            return null;
        }).when(rabbit).send(eq(PresenceMessagingConfiguration.EXCHANGE), eq(""), any(Message.class));
        String user = UUID.randomUUID().toString();
        notifierB.notifyChanged(db.roomId, db.ownerId, user, true);
        notifierB.notifyChanged(db.roomId, db.ownerId, user, false);
        for (var received : List.of(local, remote)) {
            assertThat(received).extracting(WireEnvelope::type).containsExactly("presence.changed", "presence.changed");
            assertThat(received).extracting(message -> message.payload().path("online").asBoolean()).containsExactly(true, false);
            assertThat(received.get(0).payload().path("userId").asText()).isEqualTo(user);
            assertThat(received.get(0).payload().path("observedAt").asText()).isEqualTo(clock.instant().toString());
        }
        assertThat(student).isEmpty();
        verify(channel, times(2)).basicAck(7, false); verify(channel, times(2)).basicAck(8, false);
        assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM room_event", Integer.class)).isZero();
        assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM outbox", Integer.class)).isZero();
    }

    @Test
    void remoteDeliveryRevalidatesSessionRoomOwnerAndTeacherRole() throws Exception {
        var registry = new RealtimeConnectionRegistry(meters, "app-a");
        var valid = peer(registry, db.roomId, db.ownerId, "TEACHER", true);
        var expired = peer(registry, db.roomId, db.ownerId, "TEACHER", false);
        var wrongRoom = peer(registry, UUID.randomUUID().toString(), db.ownerId, "TEACHER", true);
        var wrongRole = peer(registry, db.roomId, db.ownerId, "STUDENT", true);
        var otherTeacher = peer(registry, db.roomId, UUID.randomUUID().toString(), "TEACHER", true);
        var listener = new PresenceRabbitListener(mapper,
                new PresenceNotifier(rabbit, mapper, registry, sessions, access, clock, "app-a"));
        var channel = mock(Channel.class);
        var notification = new PresenceNotification(db.roomId, db.ownerId, UUID.randomUUID().toString(), true, clock.instant(), "app-b");
        var message = new Message(mapper.writeValueAsBytes(notification), new MessageProperties());
        listener.onMessage(message, channel, 1);
        assertThat(valid).hasSize(1);
        assertThat(List.of(expired, wrongRoom, wrongRole, otherTeacher)).allSatisfy(messages -> assertThat(messages).isEmpty());
        // A formerly valid teacher connection must also pass the current database ownership check.
        db.jdbc.update("UPDATE classroom SET owner_id=?", UUID.randomUUID().toString());
        listener.onMessage(message, channel, 2);
        assertThat(valid).hasSize(1);
        verify(channel).basicAck(1, false); verify(channel).basicAck(2, false);
    }

    @Test
    void malformedNotificationsAreRejectedWithoutRequeue() throws Exception {
        var notifier = mock(PresenceNotifier.class);
        var listener = new PresenceRabbitListener(mapper, notifier);
        var channel = mock(Channel.class);
        var valid = mapper.valueToTree(new PresenceNotification(db.roomId, db.ownerId, UUID.randomUUID().toString(), true, clock.instant(), "app-b"));
        var missing = valid.deepCopy(); ((com.fasterxml.jackson.databind.node.ObjectNode) missing).remove("online");
        var invalid = valid.deepCopy(); ((com.fasterxml.jackson.databind.node.ObjectNode) invalid).put("roomId", "invalid");
        for (String body : List.of("null", "{}", "not-json", missing.toString(), invalid.toString(), valid + " {}")) {
            listener.onMessage(new Message(body.getBytes(java.nio.charset.StandardCharsets.UTF_8), new MessageProperties()), channel, 3);
        }
        verify(channel, times(6)).basicNack(3, false, false);
        verifyNoInteractions(notifier);
    }

    @Test
    void unavailableRabbitPreservesImmediateLocalDelivery() {
        var registry = new RealtimeConnectionRegistry(meters, "app-a");
        var teacher = peer(registry, db.roomId, db.ownerId, "TEACHER", true);
        doThrow(new AmqpConnectException(new java.net.ConnectException())).when(rabbit).send(anyString(), anyString(), any(Message.class));
        var notifier = new PresenceNotifier(rabbit, mapper, registry, sessions, access, clock, "app-a");
        assertThatCode(() -> notifier.notifyChanged(db.roomId, db.ownerId, UUID.randomUUID().toString(), true)).doesNotThrowAnyException();
        assertThat(teacher).hasSize(1);
    }

    private List<WireEnvelope> peer(RealtimeConnectionRegistry registry, String room, String user, String role, boolean valid) {
        var received = new ArrayList<WireEnvelope>();
        var session = new GatewaySession(UUID.randomUUID().toString(), new SessionUser(user, role, role), clock.instant().plusSeconds(60));
        when(sessions.valid(session)).thenReturn(valid);
        registry.register(new RealtimeConnectionRegistry.Peer(UUID.randomUUID().toString(), session, () -> room, received::add, code -> { }));
        return received;
    }
}
