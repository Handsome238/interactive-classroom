package edu.classroom.realtime.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.classroom.RoomPresence;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.RealtimeDatabase;
import edu.classroom.realtime.TestClock;
import edu.classroom.realtime.application.*;
import edu.classroom.realtime.domain.*;
import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.event.EventType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.socket.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RoomWebSocketHandlerTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final TestClock clock = new TestClock();
    private final QueueExecutor executor = new QueueExecutor();
    private final List<Runnable> timers = new ArrayList<>();
    private final List<Instant> deadlines = new ArrayList<>();
    private RealtimeDatabase db;
    private SimpleMeterRegistry meters;
    private GatewaySessionVerifier sessions;
    private RoomWakeupDispatcher dispatcher;
    private RealtimeConnectionRegistry registry;
    private EventCatchupService catchup;
    private RtcSignalingRelay rtc;
    private RoundStatisticsProvider statistics;
    private RoomWebSocketHandler handler;
    private SessionUser student;
    private RoomPresence roomPresence;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        db = new RealtimeDatabase();
        student = new SessionUser(UUID.randomUUID().toString(), "学生", "STUDENT");
        db.jdbc.update("INSERT INTO membership VALUES (?, ?, 'JOINED')", db.roomId, student.userId());
        meters = new SimpleMeterRegistry();
        sessions = mock(GatewaySessionVerifier.class);
        when(sessions.valid(any())).thenReturn(true);
        dispatcher = new RoomWakeupDispatcher();
        registry = new RealtimeConnectionRegistry(meters, "app-a");
        var access = new RoomAccess(db.jdbc);
        var repository = new RoomEventRepository(db.jdbc, mapper);
        catchup = spy(new EventCatchupService(access, repository, new EventVisibilityProjector(), meters));
        var properties = new RealtimeProperties();
        properties.setRedisEnabled(false);
        roomPresence = mock(RoomPresence.class);
        ObjectProvider<RoomPresence> roomPresenceProvider = mock(ObjectProvider.class);
        when(roomPresenceProvider.getIfAvailable()).thenReturn(roomPresence);
        var presence = new PresenceService(new RedisFallback(mock(StringRedisTemplate.class), properties, clock), clock, roomPresenceProvider);
        rtc = mock(RtcSignalingRelay.class);
        statistics = mock(RoundStatisticsProvider.class);
        when(statistics.statistics(any(), any(), anyString())).thenReturn(Optional.empty());
        ObjectProvider<RoundStatisticsProvider> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(statistics);
        TaskScheduler scheduler = mock(TaskScheduler.class);
        doAnswer(invocation -> {
            timers.add(invocation.getArgument(0)); deadlines.add(invocation.getArgument(1)); return null;
        }).when(scheduler).schedule(any(Runnable.class), any(Instant.class));
        handler = new RoomWebSocketHandler(mapper, sessions, access, repository, catchup, dispatcher,
                registry, presence, rtc, provider, executor, scheduler, clock, "app-a", new RoomSessionRevoker(registry));
    }

    @AfterEach
    void closeMeters() { meters.close(); }

    @Test
    void initialSubscribeAndEveryLegalPingRefreshARoomPresence() throws Exception {
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        verify(roomPresence).heartbeat(UUID.fromString(db.roomId), student);
        command(client, "ping", db.roomId, Map.of("clientSendMs", 1));
        command(client, "ping", null, Map.of("clientSendMs", 2));
        verify(roomPresence, times(3)).heartbeat(UUID.fromString(db.roomId), student);
        command(client, "unsubscribe", db.roomId, Map.of());
        command(client, "ping", null, Map.of("clientSendMs", 3));
        verifyNoMoreInteractions(roomPresence);
    }

    @ParameterizedTest
    @EnumSource(value = EventType.class, names = {"MEMBER_KICKED", "MEMBER_LEFT"})
    void rawMemberChangesRevokeAllAffectedSubscriptionsOnBothInstancesBeforeProjection(EventType type) throws Exception {
        var remoteDispatcher = new RoomWakeupDispatcher();
        var remoteRegistry = new RealtimeConnectionRegistry(meters, "app-b");
        var remote = anotherHandler(remoteDispatcher, remoteRegistry);
        var first = connect(student); var second = connect(student); var third = connect(remote, student);
        command(first, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        command(second, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        command(remote, third, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        // 控制事件位于首个普通分页之外，且本实例没有教师连接。
        db.addRawEvent(201, type, mapper.writeValueAsString(Map.of("userId", student.userId())));
        db.jdbc.update("UPDATE membership SET state = ?", type == EventType.MEMBER_KICKED ? "KICKED" : "LEFT");
        var notification = new OutboxNotification(UUID.randomUUID().toString(), db.roomId, "201", 1,
                clock.instant(), UUID.randomUUID().toString());
        var message = new org.springframework.amqp.core.Message(mapper.writeValueAsBytes(notification),
                new org.springframework.amqp.core.MessageProperties());
        var channel = mock(com.rabbitmq.client.Channel.class);
        new RoomEventRabbitListener(mapper, dispatcher).onMessage(message, channel, 1);
        new RoomEventRabbitListener(mapper, remoteDispatcher).onMessage(message, channel, 2);
        executor.drain();
        assertThat(dispatcher.activeRooms()).isEmpty();
        assertThat(remoteDispatcher.activeRooms()).isEmpty();
        for (var client : List.of(first, second, third)) {
            assertThat(messages(client, "events.batch")).isEmpty();
            if (type == EventType.MEMBER_KICKED) { assertThat(client.closed.get().getCode()).isEqualTo(4403); }
            else {
                assertThat(client.closed.get()).isNull();
                assertThat(last(client).path("type").asText()).isEqualTo("unsubscribed");
                assertThat(last(client).path("roomId").asText()).isEqualTo(db.roomId);
            }
        }
        if (type == EventType.MEMBER_KICKED) {
            assertThat(registry.peers()).isEmpty(); assertThat(remoteRegistry.peers()).isEmpty();
        } else {
            assertThat(registry.peers()).hasSize(2); assertThat(remoteRegistry.peers()).hasSize(1);
            command(first, "ack", db.roomId, Map.of("throughSeq", "0"));
            assertThat(last(first).path("payload").path("code").asText()).isEqualTo("FORBIDDEN");
            command(first, "subscribe", db.roomId, Map.of("afterSeq", "201"));
            assertThat(last(first).path("payload").path("code").asText()).isEqualTo("FORBIDDEN");
        }
    }

    @Test
    void leftOnTheDatabaseIsGracefullyUnsubscribedEvenWhenPingArrivesBeforeTheRabbitNotification() throws Exception {
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        db.jdbc.update("UPDATE membership SET state = 'LEFT'");
        command(client, "ping", db.roomId, Map.of("clientSendMs", 1));
        assertThat(last(client).path("type").asText()).isEqualTo("unsubscribed");
        assertThat(client.closed.get()).isNull();
        assertThat(dispatcher.activeRooms()).isEmpty();
    }

    @Test
    void aRejoinedStudentsHistoryDoesNotCancelANewValidSubscription() throws Exception {
        db.addRawEvent(1, EventType.MEMBER_LEFT, mapper.writeValueAsString(Map.of("userId", student.userId())));
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        assertThat(messages(client, "unsubscribed")).isEmpty();
        assertThat(messages(client, "events.batch")).hasSize(1);
        assertThat(client.closed.get()).isNull();
        assertThat(dispatcher.activeRooms()).containsKey(db.roomId);
    }

    @Test
    void sharedSessionRevocationHasPriorityOverAnIdleHeartbeatTimeout() throws Exception {
        var client = connect(student);
        when(sessions.valid(client.context)).thenReturn(false);
        clock.advance(Duration.ofSeconds(16));
        handler.checkConnections(); executor.drain();
        assertThat(client.closed.get().getCode()).isEqualTo(4401);
    }

    @Test
    void helloPingAndBinaryPolicyUseTheWireContract() throws Exception {
        var client = connect(student);
        var hello = client.messages.get(0);
        assertThat(hello.path("type").asText()).isEqualTo("server.hello");
        assertThat(hello.path("v").asInt()).isEqualTo(1);
        assertThat(hello.path("replyTo").isNull()).isTrue();
        assertThat(hello.path("payload").path("heartbeatMs").asInt()).isEqualTo(5000);
        assertThat(hello.path("payload").path("maxFrameBytes").asInt()).isEqualTo(262144);
        assertThat(meters.get("classroom_ws_connections").tag("instance_id", "app-a").gauge().value()).isEqualTo(1);
        command(client, "ping", null, Map.of("clientSendMs", 123));
        assertThat(last(client).path("type").asText()).isEqualTo("pong");
        assertThat(last(client).path("payload").path("clientSendMs").asInt()).isEqualTo(123);
        assertThat(last(client).path("payload").path("headSeq").isNull()).isTrue();
        handler.handleMessage(client.socket, new BinaryMessage(new byte[]{1}));
        assertThat(client.closed.get()).isEqualTo(new CloseStatus(1008, "BINARY_NOT_SUPPORTED"));
        assertThat(meters.get("classroom_ws_connections").gauge().value()).isZero();
    }

    @Test
    void hiddenBatchAdvancesCursorAckReleasesItAndResubscribeAndUnsubscribeCleanUp() throws Exception {
        db.addRawEvent(1, EventType.MEMBER_KICKED, "{}");
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        assertThat(client.messages.get(1).path("type").asText()).isEqualTo("subscribed");
        var batch = messages(client, "events.batch").get(0).path("payload");
        assertThat(batch.path("events").isEmpty()).isTrue();
        assertThat(batch.path("fromSeq").asText()).isEqualTo("0");
        assertThat(batch.path("throughSeq").asText()).isEqualTo("1");
        command(client, "ack", db.roomId, Map.of("throughSeq", "2"));
        assertThat(last(client).path("payload").path("code").asText()).isEqualTo("VALIDATION_FAILED");
        command(client, "ack", db.roomId, Map.of("throughSeq", "1"));
        assertThat(last(client).path("type").asText()).isEqualTo("command.ack");
        db.addRawEvent(2, EventType.ROOM_STARTED, "{\"room\":{\"joinCode\":\"123456\"}}");
        dispatcher.wakeup(db.roomId, "2"); executor.drain();
        var second = messages(client, "events.batch").get(1).path("payload");
        assertThat(second.path("fromSeq").asText()).isEqualTo("1");
        assertThat(second.at("/events/0/payload/room/joinCode").isNull()).isTrue();
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "2"));
        assertThat(dispatcher.activeRooms()).hasSize(1);
        command(client, "unsubscribe", db.roomId, Map.of());
        assertThat(last(client).path("type").asText()).isEqualTo("unsubscribed");
        assertThat(dispatcher.activeRooms()).isEmpty();
        assertThat(db.jdbc.queryForObject("SELECT state FROM membership", String.class)).isEqualTo("JOINED");
    }

    @Test
    void thirtyThirdUnconfirmedBatchTriggers4408EvenWhenEveryEventIsHidden() throws Exception {
        fakePages(3300, 100, 0);
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        assertThat(messages(client, "events.batch")).hasSize(32);
        assertOverflow(client);
    }

    @Test
    void unconfirmedBytesOverOneMiBTrigger4408BeforeThirtyTwoBatches() throws Exception {
        fakePages(6, 1, 200_000);
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        assertThat(messages(client, "events.batch")).hasSize(5);
        assertOverflow(client);
    }

    @Test
    void oversizedEncodedBatchesAreSplitAndEveryFrameStaysWithin256KiB() throws Exception {
        fakePages(2, 100, 150_000);
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        assertThat(messages(client, "events.batch")).hasSize(2);
        assertThat(client.bytes).allMatch(length -> length <= RoomWebSocketHandler.MAX_FRAME_BYTES);
        assertThat(client.closed.get()).isNull();
    }

    @Test
    void ackedBatchesDoNotAccumulateTowardTheThirtyTwoBatchLimit() throws Exception {
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        for (int seq = 1; seq <= 40; seq++) {
            db.addRawEvent(seq, EventType.MEMBER_KICKED, "{}");
            dispatcher.wakeup(db.roomId, Integer.toString(seq)); executor.drain();
            command(client, "ack", db.roomId, Map.of("throughSeq", Integer.toString(seq)));
        }
        assertThat(messages(client, "events.batch")).hasSize(40);
        assertThat(client.closed.get()).isNull();
    }

    @Test
    void expiredCursorRequiresSnapshotAndLeftMembersCannotSubscribe() throws Exception {
        db.addRawEvent(5, EventType.MEMBER_KICKED, "{}");
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        assertThat(last(client).path("type").asText()).isEqualTo("sync.required");
        assertThat(last(client).path("payload").path("reason").asText()).isEqualTo("CURSOR_EXPIRED");
        assertThat(client.closed.get().getCode()).isEqualTo(4408);
        db.jdbc.update("UPDATE membership SET state = 'LEFT'");
        var left = connect(student);
        command(left, "subscribe", db.roomId, Map.of("afterSeq", "5"));
        assertThat(last(left).path("payload").path("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(dispatcher.activeRooms()).isEmpty();
    }

    @Test
    void revocationAndHeartbeatExpiryRemoveConnectionsAndSubscriptions() throws Exception {
        var revoked = connect(student);
        command(revoked, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        var revoker = new RoomSessionRevoker(registry);
        revoker.onSessionRevoked(new SessionRevoked(revoked.context.sessionId()));
        assertThat(revoked.closed.get().getCode()).isEqualTo(4401);
        assertThat(dispatcher.activeRooms()).isEmpty();
        var kicked = connect(student);
        command(kicked, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        revoker.revokeRoomUser(UUID.fromString(db.roomId), student.userId());
        assertThat(kicked.closed.get().getCode()).isEqualTo(4403);
        var heartbeat = connect(student);
        clock.advance(Duration.ofSeconds(14));
        command(heartbeat, "ping", null, Map.of("clientSendMs", 10));
        clock.advance(Duration.ofSeconds(14)); handler.checkConnections(); executor.drain();
        assertThat(heartbeat.closed.get()).isNull();
        clock.advance(Duration.ofSeconds(1)); handler.checkConnections(); executor.drain();
        assertThat(heartbeat.closed.get().getReason()).isEqualTo("HEARTBEAT_TIMEOUT");
        var expired = connect(student);
        when(sessions.valid(expired.context)).thenReturn(false);
        command(expired, "ping", null, Map.of("clientSendMs", 10));
        assertThat(expired.closed.get().getCode()).isEqualTo(4401);
    }

    @Test
    void statisticsCoalesceForAllTeacherConnectionsInOneHundredMilliseconds() throws Exception {
        var owner = new SessionUser(db.ownerId, "教师", "TEACHER");
        var first = connect(owner); var second = connect(owner);
        command(first, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        command(second, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        db.addRawEvent(1, EventType.ANSWER_ACCEPTED, "{}");
        dispatcher.wakeup(db.roomId, "1"); executor.drain();
        assertThat(timers).hasSize(1);
        assertThat(deadlines).containsExactly(clock.instant().plusMillis(100));
        when(statistics.statistics(any(), any(), anyString())).thenReturn(Optional.of(mapper.createObjectNode().put("throughSeq", "1")));
        timers.get(0).run(); executor.drain();
        verify(statistics, times(1)).statistics(eq(UUID.fromString(db.roomId)), eq(owner), eq("1"));
        assertThat(messages(first, "stats.updated")).hasSize(1);
        assertThat(messages(second, "stats.updated")).hasSize(1);
    }

    @Test
    void rtcAcknowledgesSuccessfulRelayAndRepeatedRateLimitsClose1008() throws Exception {
        var client = connect(student);
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "0"));
        Map<String, Object> payload = Map.of("callId", UUID.randomUUID().toString(), "negotiationId", UUID.randomUUID().toString(), "sdp", "test-sdp");
        command(client, "rtc.answer", db.roomId, payload);
        assertThat(last(client).path("type").asText()).isEqualTo("command.ack");
        verify(rtc).relay(eq(client.context), eq(db.roomId), eq("rtc.answer"), anyString(), any());
        doThrow(new RateLimitedException(1)).when(rtc).relay(any(), anyString(), anyString(), anyString(), any());
        for (int i = 0; i < 3; i++) { command(client, "rtc.answer", db.roomId, payload); }
        assertThat(last(client).path("payload").path("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(last(client).path("payload").path("retryable").asBoolean()).isTrue();
        assertThat(client.closed.get().getCode()).isEqualTo(1008);
    }

    @Test
    void invalidCommandsReturnSafeValidationErrors() throws Exception {
        var client = connect(student);
        command(client, "unknown.write", null, Map.of());
        assertThat(last(client).path("payload").path("code").asText()).isEqualTo("VALIDATION_FAILED");
        handler.handleMessage(client.socket, new TextMessage("not-json"));
        assertThat(last(client).path("payload").path("code").asText()).isEqualTo("VALIDATION_FAILED");
        command(client, "subscribe", db.roomId, Map.of("afterSeq", "00"));
        assertThat(last(client).path("payload").path("code").asText()).isEqualTo("VALIDATION_FAILED");
    }

    private void fakePages(long head, int step, int textSize) {
        db.jdbc.update("UPDATE classroom_writer SET last_seq = ?", head);
        doAnswer(invocation -> {
            EventCatchupQuery query = invocation.getArgument(2);
            long after = query.afterSeq().longValueExact();
            long end = Math.min(head, after + Math.min(step, query.limit()));
            var views = new ArrayList<EventView>();
            if (textSize > 0) {
                for (long seq = after + 1; seq <= end; seq++) {
                    views.add(new EventView(UUID.randomUUID().toString(), db.roomId, Long.toString(seq), EventType.CALL_TEXT,
                            clock.instant(), 1, mapper.createObjectNode().put("text", "x".repeat(textSize))));
                }
            }
            return new EventPage(views, Long.toString(end), Long.toString(head), end < head);
        }).when(catchup).catchupForSubscription(any(), any(), any());
    }

    private Client connect(SessionUser user) throws Exception {
        return connect(handler, user);
    }

    private Client connect(RoomWebSocketHandler target, SessionUser user) throws Exception {
        var socket = mock(WebSocketSession.class);
        var context = new GatewaySession(UUID.randomUUID().toString(), user, clock.instant().plusSeconds(3600));
        var client = new Client(socket, context);
        when(socket.getId()).thenReturn(UUID.randomUUID().toString());
        when(socket.getAttributes()).thenReturn(new HashMap<>(Map.of(GatewaySession.ATTRIBUTE, context)));
        var open = new AtomicBoolean(true);
        when(socket.isOpen()).thenAnswer(invocation -> open.get());
        doAnswer(invocation -> {
            TextMessage message = invocation.getArgument(0);
            client.messages.add(mapper.readTree(message.getPayload())); client.bytes.add(message.asBytes().length); return null;
        }).when(socket).sendMessage(any());
        doAnswer(invocation -> { client.closed.set(invocation.getArgument(0)); open.set(false); return null; }).when(socket).close(any(CloseStatus.class));
        target.afterConnectionEstablished(socket);
        return client;
    }

    private void command(Client client, String type, String room, Object payload) throws Exception {
        command(handler, client, type, room, payload);
    }

    private void command(RoomWebSocketHandler target, Client client, String type, String room, Object payload) throws Exception {
        var envelope = new WireEnvelope(1, type, UUID.randomUUID().toString(), null, room, clock.instant(), mapper.valueToTree(payload));
        target.handleMessage(client.socket, new TextMessage(mapper.writeValueAsString(envelope)));
        executor.drain();
    }

    @SuppressWarnings("unchecked")
    private RoomWebSocketHandler anotherHandler(RoomWakeupDispatcher remoteDispatcher, RealtimeConnectionRegistry remoteRegistry) {
        var properties = new RealtimeProperties(); properties.setRedisEnabled(false);
        var presence = new PresenceService(new RedisFallback(mock(StringRedisTemplate.class), properties, clock), clock);
        ObjectProvider<RoundStatisticsProvider> provider = mock(ObjectProvider.class);
        return new RoomWebSocketHandler(mapper, sessions, new RoomAccess(db.jdbc), new RoomEventRepository(db.jdbc, mapper),
                catchup, remoteDispatcher, remoteRegistry, presence, rtc, provider, executor, mock(TaskScheduler.class), clock,
                "app-b", new RoomSessionRevoker(remoteRegistry));
    }

    private JsonNode last(Client client) { return client.messages.get(client.messages.size() - 1); }
    private List<JsonNode> messages(Client client, String type) {
        return client.messages.stream().filter(message -> message.path("type").asText().equals(type)).toList();
    }
    private void assertOverflow(Client client) {
        assertThat(last(client).path("type").asText()).isEqualTo("sync.required");
        assertThat(last(client).path("payload").path("reason").asText()).isEqualTo("BUFFER_OVERFLOW");
        assertThat(last(client).path("payload").path("snapshotUrl").asText()).isEqualTo("/api/v1/rooms/" + db.roomId + "/snapshot");
        assertThat(client.closed.get()).isEqualTo(new CloseStatus(4408, "BUFFER_OVERFLOW"));
        assertThat(registry.peers()).isEmpty();
    }

    private static final class Client {
        private final WebSocketSession socket;
        private final GatewaySession context;
        private final List<JsonNode> messages = new ArrayList<>();
        private final List<Integer> bytes = new ArrayList<>();
        private final AtomicReference<CloseStatus> closed = new AtomicReference<>();
        private Client(WebSocketSession socket, GatewaySession context) { this.socket = socket; this.context = context; }
    }

    private static final class QueueExecutor implements Executor {
        private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        @Override public void execute(Runnable task) { queue.addLast(task); }
        private void drain() { while (!queue.isEmpty()) { queue.removeFirst().run(); } }
    }
}
