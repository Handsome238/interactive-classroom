package edu.classroom.realtime.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.SerializationFeature;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.realtime.application.EventCatchupService;
import edu.classroom.realtime.application.GatewaySessionVerifier;
import edu.classroom.realtime.application.PresenceService;
import edu.classroom.realtime.application.PresenceNotifier;
import edu.classroom.realtime.application.ProtocolValues;
import edu.classroom.realtime.application.RateLimitedException;
import edu.classroom.realtime.application.RealtimeConnectionRegistry;
import edu.classroom.realtime.application.RoomWakeupDispatcher;
import edu.classroom.realtime.application.RoomSessionRevoker;
import edu.classroom.realtime.application.RoundStatisticsProvider;
import edu.classroom.realtime.application.RtcSignalingRelay;
import edu.classroom.realtime.domain.EventCatchupQuery;
import edu.classroom.realtime.domain.GatewaySession;
import edu.classroom.realtime.domain.WireEnvelope;
import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import edu.classroom.shared.event.EventType;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

@Component
public class RoomWebSocketHandler extends AbstractWebSocketHandler {
    public static final int MAX_FRAME_BYTES = 262_144;
    private static final int MAX_PENDING_BYTES = 1_048_576;
    private final ObjectMapper mapper;
    private final ObjectReader reader;
    private final GatewaySessionVerifier sessions;
    private final RoomAccess access;
    private final RoomEventRepository events;
    private final EventCatchupService catchup;
    private final RoomWakeupDispatcher dispatcher;
    private final RealtimeConnectionRegistry registry;
    private final RoomSessionRevoker revoker;
    private final PresenceService presence;
    private final PresenceNotifier presenceNotifier;
    private final RtcSignalingRelay rtc;
    private final ObjectProvider<RoundStatisticsProvider> statistics;
    private final Executor executor;
    private Executor teacherExecutor;
    private Executor heartbeatExecutor;
    private final TaskScheduler scheduler;
    private final Clock clock;
    private final String instanceId;
    private final ConcurrentHashMap<String, Connection> connections = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> statisticsQueued = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RoomMembershipScan> membershipScans = new ConcurrentHashMap<>();

    public RoomWebSocketHandler(ObjectMapper mapper, GatewaySessionVerifier sessions, RoomAccess access,
                                RoomEventRepository events, EventCatchupService catchup, RoomWakeupDispatcher dispatcher,
                                RealtimeConnectionRegistry registry, PresenceService presence, RtcSignalingRelay rtc,
                                ObjectProvider<RoundStatisticsProvider> statistics,
                                @Qualifier("gatewayExecutor") Executor executor,
                                @Qualifier("gatewayTaskScheduler") TaskScheduler scheduler,
                                Clock clock, @Value("${app.instance-id}") String instanceId, RoomSessionRevoker revoker,
                                PresenceNotifier presenceNotifier) {
        this.mapper = mapper.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        reader = this.mapper.readerFor(WireEnvelope.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.sessions = sessions; this.access = access; this.events = events; this.catchup = catchup;
        this.dispatcher = dispatcher; this.registry = registry; this.presence = presence; this.rtc = rtc;
        this.statistics = statistics; this.executor = executor; this.scheduler = scheduler;
        this.clock = clock; this.instanceId = instanceId;
        this.teacherExecutor = executor;
        this.heartbeatExecutor = executor;
        this.revoker = revoker; this.presenceNotifier = presenceNotifier;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void deliveryExecutors(@Qualifier("teacherDeliveryExecutor") Executor teacher,
                           @Qualifier("heartbeatExecutor") Executor heartbeat) {
        this.teacherExecutor = teacher;
        this.heartbeatExecutor = heartbeat;
    }

    private Executor deliveryExecutor(Connection connection) {
        return "TEACHER".equals(connection.context.user().role()) ? teacherExecutor : executor;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession socket) throws Exception {
        if (!(socket.getAttributes().get(GatewaySession.ATTRIBUTE) instanceof GatewaySession context) || !sessions.valid(context)) {
            socket.close(new CloseStatus(4401, "SESSION_EXPIRED"));
            return;
        }
        socket.setTextMessageSizeLimit(MAX_FRAME_BYTES);
        var connection = new Connection(new ConcurrentWebSocketSessionDecorator(socket, 5000, MAX_PENDING_BYTES), context);
        connections.put(socket.getId(), connection);
        registry.register(new RealtimeConnectionRegistry.Peer(connection.id, context, () -> connection.roomId,
                envelope -> execute(connection, () -> receive(connection, envelope)),
                code -> close(connection, code, code == 4403 ? "PERMISSION_REVOKED" : "SESSION_EXPIRED")));
        connection.lock.lock();
        try {
            send(connection, envelope("server.hello", null, null, Map.of("connectionId", connection.id,
                    "instanceId", instanceId, "heartbeatMs", 5000, "maxFrameBytes", MAX_FRAME_BYTES,
                    "serverTime", clock.instant())));
        } finally { connection.lock.unlock(); }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession socket, BinaryMessage message) {
        var connection = connections.get(socket.getId());
        if (connection != null) { close(connection, 1008, "BINARY_NOT_SUPPORTED"); }
    }

    @Override
    protected void handleTextMessage(WebSocketSession socket, TextMessage message) {
        var connection = connections.get(socket.getId());
        if (connection == null) { return; }
        if (message.asBytes().length > MAX_FRAME_BYTES) { close(connection, 1008, "FRAME_TOO_LARGE"); return; }
        WireEnvelope command;
        try {
            command = reader.readValue(message.getPayload());
            if (command == null || command.v() != 1 || command.type() == null || command.type().isBlank()
                    || command.sentAt() == null || command.replyTo() != null || command.payload() == null
                    || !command.payload().isObject()) { ProtocolValues.invalid(); }
            ProtocolValues.uuid(command.msgId());
            if (command.roomId() != null) { ProtocolValues.uuid(command.roomId()); }
        } catch (Exception e) {
            error(connection, null, ErrorCode.VALIDATION_FAILED);
            return;
        }
        connection.lock.lock();
        try {
            try {
                if (!authorized(connection)) { return; }
                if (!command.type().equals("subscribe") && connection.roomId != null) {
                    if (!verifyMembership(connection)) { return; }
                }
                if (connection.roomId == null && command.roomId() != null
                        && !command.type().equals("subscribe") && !command.type().equals("ping")) {
                    access.requireMember(UUID.fromString(command.roomId()), connection.context.user(), false);
                }
                if (!command.type().equals("subscribe") && !command.type().equals("ping")
                        && (connection.roomId == null || !connection.roomId.equals(command.roomId()))) { ProtocolValues.invalid(); }
                switch (command.type()) {
                    case "subscribe" -> subscribe(connection, command);
                    case "unsubscribe" -> {
                        ProtocolValues.fields(command.payload());
                        String room = connection.roomId;
                        unsubscribe(connection);
                        send(connection, envelope("unsubscribed", command.msgId(), room, Map.of()));
                    }
                    case "ack" -> acknowledge(connection, command);
                    case "ping" -> ping(connection, command);
                    case "rtc.offer", "rtc.answer", "rtc.ice" -> signal(connection, command);
                    default -> error(connection, command.msgId(), ErrorCode.VALIDATION_FAILED);
                }
            } catch (RateLimitedException e) {
                error(connection, command.msgId(), ErrorCode.RATE_LIMITED);
                if (++connection.rtcViolations >= 3) { close(connection, 1008, "RATE_LIMITED"); }
            } catch (BusinessException e) {
                if (e.code() == ErrorCode.CURSOR_EXPIRED) {
                    syncRequired(connection, command.roomId(), "CURSOR_EXPIRED");
                } else {
                    if (e.code() == ErrorCode.FORBIDDEN && connection.roomId != null) { membershipRejected(connection); }
                    else { error(connection, command.msgId(), e.code()); }
                }
            } catch (RuntimeException e) {
                error(connection, command.msgId(), ErrorCode.INTERNAL_ERROR);
                close(connection, 1011, "INTERNAL_ERROR");
            }
        } finally { connection.lock.unlock(); }
    }

    private void subscribe(Connection connection, WireEnvelope command) {
        String room = ProtocolValues.uuid(command.roomId());
        ProtocolValues.fields(command.payload(), "afterSeq");
        String after = ProtocolValues.sequence(command.payload(), "afterSeq");
        access.requireMember(UUID.fromString(room), connection.context.user(), false);
        var page = catchup.catchupForSubscription(UUID.fromString(room), connection.context.user(), EventCatchupQuery.parse(after, null, "100"));
        unsubscribe(connection);
        connection.ownerId = events.head(UUID.fromString(room)).ownerId();
        connection.deliveredSeq = Long.parseLong(after);
        connection.confirmedSeq = connection.deliveredSeq;
        long initialSeq = Long.parseLong(page.headSeq());
        synchronized (connection.head) {
            connection.roomId = room;
            connection.head.set(initialSeq);
        }
        connection.membershipSinceSeq = initialSeq;
        membershipScans.compute(room, (key, existing) -> {
            if (existing == null) { return new RoomMembershipScan(initialSeq); }
            existing.subscribers.incrementAndGet();
            return existing;
        });
        connection.subscription = dispatcher.register(room, seq -> enqueueBatches(connection, room, Long.parseLong(seq)));
        long latestSeq = events.head(UUID.fromString(room)).lastSeq();
        long targetHead = Math.max(Math.max(Long.parseLong(page.headSeq()), latestSeq), connection.head.get());
        connection.head.accumulateAndGet(targetHead, Math::max);
        send(connection, envelope("subscribed", command.msgId(), room,
                Map.of("afterSeq", after, "headSeq", Long.toString(targetHead))));
        heartbeatPresence(connection);
        enqueueBatches(connection, room, targetHead);
    }

    private void acknowledge(Connection connection, WireEnvelope command) {
        ProtocolValues.fields(command.payload(), "throughSeq");
        BigInteger through = new BigInteger(ProtocolValues.sequence(command.payload(), "throughSeq"));
        if (through.compareTo(BigInteger.valueOf(connection.deliveredSeq)) > 0) { ProtocolValues.invalid(); }
        connection.confirmedSeq = Math.max(connection.confirmedSeq, through.longValueExact());
        while (!connection.inFlight.isEmpty() && connection.inFlight.peekFirst().throughSeq <= connection.confirmedSeq) {
            connection.pendingBytes -= connection.inFlight.removeFirst().bytes;
        }
        accepted(connection, command);
    }

    private void ping(Connection connection, WireEnvelope command) {
        ProtocolValues.fields(command.payload(), "clientSendMs");
        JsonNode clientTime = command.payload().path("clientSendMs");
        if (!clientTime.isNumber() || !Double.isFinite(clientTime.asDouble())
                || (command.roomId() != null && !command.roomId().equals(connection.roomId))) { ProtocolValues.invalid(); }
        long receive = clock.millis();
        connection.lastHeartbeatAt = receive;
        var payload = new HashMap<String, Object>();
        payload.put("clientSendMs", clientTime);
        payload.put("serverReceiveMs", receive);
        payload.put("serverSendMs", clock.millis());
        payload.put("headSeq", connection.roomId == null ? null : Long.toString(events.head(UUID.fromString(connection.roomId)).lastSeq()));
        send(connection, envelope("pong", command.msgId(), connection.roomId, payload));
        heartbeatPresence(connection);
    }

    private void signal(Connection connection, WireEnvelope command) {
        if (!connection.recentRtc.contains(command.msgId())) {
            rtc.relay(connection.context, connection.roomId, command.type(), command.msgId(), command.payload());
            connection.recentRtc.add(command.msgId());
            if (connection.recentRtc.size() > 256) { connection.recentRtc.remove(connection.recentRtc.iterator().next()); }
        }
        connection.rtcViolations = 0;
        accepted(connection, command);
    }

    private void accepted(Connection connection, WireEnvelope command) {
        send(connection, envelope("command.ack", command.msgId(), connection.roomId, Map.of("accepted", true)));
    }

    private void enqueueBatches(Connection connection, String room, long upper) {
        // 广播回调只推进目标序号。与换房共用短锁，避免一个慢连接的数据库查询或发包阻塞全班。
        synchronized (connection.head) {
            if (!room.equals(connection.roomId) || connection.closed) { return; }
            connection.head.accumulateAndGet(upper, Math::max);
            if (!connection.scanQueued.compareAndSet(false, true)) { return; }
        }
        try {
            deliveryExecutor(connection).execute(() -> scanNextBatch(connection, room));
        } catch (RuntimeException e) {
            connection.scanQueued.set(false);
            close(connection, 1013, "OVERLOADED");
        }
    }

    private void scanNextBatch(Connection connection, String room) {
        try {
            long upper = connection.head.get();
            // Do not hold this connection's lock while revoking other connections.
            processMembershipChanges(connection, room, upper);
            connection.lock.lock();
            try {
                if (room.equals(connection.roomId) && authorized(connection)) { sendBatches(connection, upper); }
            } catch (BusinessException e) {
                if (e.code() == ErrorCode.CURSOR_EXPIRED) { syncRequired(connection, room, "CURSOR_EXPIRED"); }
                else if (e.code() == ErrorCode.FORBIDDEN) { membershipRejected(connection); }
                else { error(connection, null, e.code()); close(connection, 1011, "CATCHUP_FAILED"); }
            } finally { connection.lock.unlock(); }
        } catch (RuntimeException e) { close(connection, 1011, "INTERNAL_ERROR"); }
        finally {
            String nextRoom;
            long nextHead;
            connection.lock.lock();
            try {
                connection.scanQueued.set(false);
                nextRoom = connection.closed ? null : connection.roomId;
                nextHead = connection.head.get();
                if (nextRoom != null && connection.deliveredSeq >= nextHead) {
                    scheduleStatistics(connection);
                    nextRoom = null;
                }
            } finally { connection.lock.unlock(); }
            // Each task sends at most one batch and releases the fair lock before queuing another.
            if (nextRoom != null) { enqueueBatches(connection, nextRoom, nextHead); }
        }
    }

    private void processMembershipChanges(Connection source, String room, long upper) {
        if (source.closed || !room.equals(source.roomId)) { return; }
        var scan = membershipScans.get(room);
        if (scan == null || scan.scannedSeq >= upper) { return; }
        // 按课堂串行扫描成员变更，避免同课堂所有学生连接重复查询 room_event；不持有单连接锁，避免与撤权死锁。
        scan.lock.lock();
        try {
            long cursor = scan.scannedSeq;
            if (cursor >= upper) { return; }
            UUID roomId = UUID.fromString(room);
            while (cursor < upper) {
                var changes = events.membershipChanges(roomId, cursor, upper, 100);
                if (changes.isEmpty()) { break; }
                for (var event : changes) {
                    String userId = event.payload().path("userId").asText();
                    if (event.type() == EventType.MEMBER_KICKED) {
                        revoker.revokeRoomUser(roomId, userId);
                    } else {
                        for (var peer : connections.values()) {
                            peer.lock.lock();
                            try {
                                if (room.equals(peer.roomId) && userId.equals(peer.context.user().userId())
                                        && event.roomSeq() > peer.membershipSinceSeq) { unsubscribeAndNotify(peer); }
                            } finally { peer.lock.unlock(); }
                        }
                    }
                }
                cursor = changes.get(changes.size() - 1).roomSeq();
            }
            if (upper > scan.scannedSeq) {
                scan.scannedSeq = upper;
            }
        } finally { scan.lock.unlock(); }
    }

    private void sendBatches(Connection connection, long upper) {
        if (!connection.closed && connection.deliveredSeq < upper) {
            int limit = 100;
            byte[] bytes;
            long through;
            do {
                var page = catchup.catchupForSubscription(UUID.fromString(connection.roomId), connection.context.user(),
                        EventCatchupQuery.parse(Long.toString(connection.deliveredSeq), Long.toString(upper), Integer.toString(limit)));
                through = Long.parseLong(page.scannedThroughSeq());
                if (through <= connection.deliveredSeq) { syncRequired(connection, connection.roomId, "CURSOR_EXPIRED"); return; }
                bytes = encode(envelope("events.batch", null, connection.roomId, Map.of("fromSeq", Long.toString(connection.deliveredSeq),
                        "throughSeq", page.scannedThroughSeq(), "headSeq", page.headSeq(), "events", page.events())));
                if (bytes.length <= MAX_FRAME_BYTES) { break; }
                if (limit == 1) { syncRequired(connection, connection.roomId, "BUFFER_OVERFLOW"); return; }
                limit = Math.max(1, limit / 2);
            } while (true);
            if (connection.inFlight.size() >= 32 || connection.pendingBytes + bytes.length > MAX_PENDING_BYTES) {
                syncRequired(connection, connection.roomId, "BUFFER_OVERFLOW");
                return;
            }
            connection.inFlight.addLast(new InFlightBatch(through, bytes.length));
            connection.pendingBytes += bytes.length;
            sendBytes(connection, bytes);
            connection.deliveredSeq = through;
        }
    }

    private void scheduleStatistics(Connection connection) {
        if (connection.closed || !connection.context.user().userId().equals(connection.ownerId)) { return; }
        String room = connection.roomId;
        if (statisticsQueued.putIfAbsent(room, true) != null) { return; }
        try {
            scheduler.schedule(() -> {
                statisticsQueued.remove(room);
                connections.values().stream().filter(peer -> room.equals(peer.roomId)
                        && peer.context.user().userId().equals(peer.ownerId))
                        .max(java.util.Comparator.comparingLong(peer -> peer.deliveredSeq))
                        .ifPresent(peer -> execute(peer, () -> {
                    if (!room.equals(peer.roomId) || !authorized(peer)) { return; }
                    access.requireMember(UUID.fromString(room), peer.context.user(), false);
                    var provider = statistics.getIfAvailable();
                    if (provider != null) {
                        provider.statistics(UUID.fromString(room), peer.context.user(), Long.toString(peer.deliveredSeq))
                                .ifPresent(payload -> registry.deliver(room, peer.ownerId, envelope("stats.updated", null, room, payload)));
                    }
                }));
            }, clock.instant().plusMillis(100));
        } catch (RuntimeException e) { statisticsQueued.remove(room); throw e; }
    }

    private void heartbeatPresence(Connection connection) {
        if (connection.roomId == null) { return; }
        var snapshot = presence.heartbeat(connection.roomId, connection.context.user(), instanceId, connection.id);
        if (snapshot.becameOnline() && !connection.context.user().userId().equals(connection.ownerId)) {
            presenceChanged(connection.roomId, connection.ownerId, connection.context.user().userId(), true);
        }
    }

    private void presenceChanged(String room, String owner, String user, boolean online) {
        presenceNotifier.notifyChanged(room, owner, user, online);
    }

    private void receive(Connection connection, WireEnvelope envelope) {
        if (connection.roomId != null && connection.roomId.equals(envelope.roomId()) && authorized(connection)) {
            if (envelope.type().equals("presence.changed")) {
                access.requireTeacher(UUID.fromString(connection.roomId), connection.context.user());
            } else { access.requireMember(UUID.fromString(connection.roomId), connection.context.user(), false); }
            send(connection, envelope);
        }
    }

    private void execute(Connection connection, Runnable action) {
        try {
            deliveryExecutor(connection).execute(() -> {
                connection.lock.lock();
                try {
                    if (connection.closed) { return; }
                    try { action.run(); }
                    catch (BusinessException e) {
                        if (e.code() == ErrorCode.FORBIDDEN && connection.roomId != null) { membershipRejected(connection); }
                        else { close(connection, 1011, "DELIVERY_REJECTED"); }
                    }
                    catch (RuntimeException e) { close(connection, 1011, "INTERNAL_ERROR"); }
                } finally { connection.lock.unlock(); }
            });
        } catch (RuntimeException e) { close(connection, 1013, "OVERLOADED"); }
    }

    private boolean authorized(Connection connection) {
        if (connection.closed) { return false; }
        if (!sessions.valid(connection.context)) { close(connection, 4401, "SESSION_EXPIRED"); return false; }
        return true;
    }

    public void checkConnections() {
        for (var connection : connections.values()) {
            // 慢查询不能让同一连接的巡检逐秒堆积，更不能挤掉答题、举手的推送。
            if (!connection.checkQueued.compareAndSet(false, true)) continue;
            try {
                heartbeatExecutor.execute(() -> {
                    try {
                        if (!connection.lock.tryLock()) return;
                        try {
                            if (!authorized(connection)) return;
                            if (clock.millis() - connection.lastHeartbeatAt >= 15_000) {
                                close(connection, 1008, "HEARTBEAT_TIMEOUT");
                            } else if (connection.roomId != null) {
                                verifyMembership(connection);
                            }
                        } catch (RuntimeException error) {
                            close(connection, 1011, "INTERNAL_ERROR");
                        } finally { connection.lock.unlock(); }
                    } finally { connection.checkQueued.set(false); }
                });
            } catch (java.util.concurrent.RejectedExecutionException full) {
                connection.checkQueued.set(false); // 下次巡检再试，发送数据时仍然实时校验会话和成员身份。
            }
        }
    }

    private boolean verifyMembership(Connection connection) {
        try {
            access.requireMember(UUID.fromString(connection.roomId), connection.context.user(), false);
            return true;
        } catch (BusinessException e) {
            if (e.code() != ErrorCode.FORBIDDEN) { throw e; }
            membershipRejected(connection);
            return false;
        }
    }

    private void membershipRejected(Connection connection) {
        if ("LEFT".equals(events.membershipState(UUID.fromString(connection.roomId), connection.context.user().userId()))) {
            unsubscribeAndNotify(connection);
        } else { close(connection, 4403, "PERMISSION_REVOKED"); }
    }

    private void unsubscribeAndNotify(Connection connection) {
        String room = connection.roomId;
        unsubscribe(connection);
        send(connection, envelope("unsubscribed", null, room, Map.of()));
    }

    private void unsubscribe(Connection connection) {
        if (connection.subscription != null) { connection.subscription.close(); connection.subscription = null; }
        String room = connection.roomId;
        synchronized (connection.head) {
            connection.roomId = null;
            connection.head.set(0);
        }
        connection.inFlight.clear();
        connection.pendingBytes = 0;
        if (room != null) {
            membershipScans.computeIfPresent(room, (key, existing) ->
                    existing.subscribers.decrementAndGet() <= 0 ? null : existing);
            var snapshot = presence.disconnect(room, connection.context.user().userId(), instanceId, connection.id);
            if (!snapshot.online() && !connection.context.user().userId().equals(connection.ownerId)) {
                presenceChanged(room, connection.ownerId, connection.context.user().userId(), false);
            }
        }
    }

    private void syncRequired(Connection connection, String room, String reason) {
        send(connection, envelope("sync.required", null, room,
                Map.of("reason", reason, "snapshotUrl", "/api/v1/rooms/" + room + "/snapshot")));
        close(connection, 4408, reason);
    }

    private void error(Connection connection, String replyTo, ErrorCode code) {
        send(connection, envelope("system.error", replyTo, connection.roomId, Map.of("code", code.name(),
                "message", code.message(), "retryable", code == ErrorCode.RATE_LIMITED || code.retryable(),
                "requestId", UUID.randomUUID().toString())));
    }

    private WireEnvelope envelope(String type, String replyTo, String room, Object payload) {
        return new WireEnvelope(1, type, UUID.randomUUID().toString(), replyTo, room, clock.instant(), mapper.valueToTree(payload));
    }

    private byte[] encode(WireEnvelope envelope) {
        try { return mapper.writeValueAsBytes(envelope); }
        catch (IOException e) { throw new IllegalStateException("Cannot encode gateway message"); }
    }

    private void send(Connection connection, WireEnvelope envelope) {
        byte[] bytes = encode(envelope);
        if (bytes.length > MAX_FRAME_BYTES) { close(connection, 4408, "BUFFER_OVERFLOW"); return; }
        sendBytes(connection, bytes);
    }

    private void sendBytes(Connection connection, byte[] bytes) {
        if (!connection.closed) {
            try { connection.socket.sendMessage(new TextMessage(bytes)); }
            catch (IOException | RuntimeException e) { close(connection, 1011, "SEND_FAILED"); }
        }
    }

    private void close(Connection connection, int code, String reason) {
        connection.lock.lock();
        try {
            if (connection.closed) { return; }
            connection.closed = true;
            connections.remove(connection.socket.getId(), connection);
            registry.remove(connection.id);
            unsubscribe(connection);
            try { connection.socket.close(new CloseStatus(code, reason)); }
            catch (IOException e) { /* 连接已从本实例清理。 */ }
        } finally { connection.lock.unlock(); }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        var connection = connections.get(socket.getId());
        if (connection != null) { close(connection, status.getCode(), status.getReason()); }
    }

    @Override
    public void handleTransportError(WebSocketSession socket, Throwable exception) {
        var connection = connections.get(socket.getId());
        if (connection != null) { close(connection, 1011, "TRANSPORT_ERROR"); }
    }

    private final class Connection {
        private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock(true);
        private final String id = UUID.randomUUID().toString();
        private final WebSocketSession socket;
        private final GatewaySession context;
        private final ArrayDeque<InFlightBatch> inFlight = new ArrayDeque<>();
        private final LinkedHashSet<String> recentRtc = new LinkedHashSet<>();
        private final AtomicLong head = new AtomicLong();
        private final AtomicBoolean scanQueued = new AtomicBoolean();
        private final AtomicBoolean checkQueued = new AtomicBoolean();
        private volatile String roomId;
        private volatile boolean closed;
        private volatile long lastHeartbeatAt;
        private String ownerId;
        private volatile long deliveredSeq;
        private long confirmedSeq;
        private volatile long membershipSinceSeq;
        private int pendingBytes;
        private int rtcViolations;
        private RoomWakeupDispatcher.Subscription subscription;

        private Connection(WebSocketSession socket, GatewaySession context) {
            this.socket = socket; this.context = context; this.lastHeartbeatAt = clock.millis();
        }
    }

    private record InFlightBatch(long throughSeq, int bytes) { }

    private static final class RoomMembershipScan {
        private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        private final java.util.concurrent.atomic.AtomicInteger subscribers = new java.util.concurrent.atomic.AtomicInteger(1);
        private volatile long scannedSeq;

        private RoomMembershipScan(long initialSeq) {
            this.scannedSeq = initialSeq;
        }
    }
}
