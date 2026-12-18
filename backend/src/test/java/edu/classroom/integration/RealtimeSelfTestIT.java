package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.TestClock;
import edu.classroom.realtime.api.RoomWebSocketHandler;
import edu.classroom.realtime.application.EventCatchupService;
import edu.classroom.realtime.application.GatewaySessionVerifier;
import edu.classroom.realtime.application.PresenceNotifier;
import edu.classroom.realtime.application.PresenceService;
import edu.classroom.realtime.application.RealtimeConnectionRegistry;
import edu.classroom.realtime.application.RealtimeProperties;
import edu.classroom.realtime.application.RedisFallback;
import edu.classroom.realtime.application.RoomSessionRevoker;
import edu.classroom.realtime.application.RoomWakeupDispatcher;
import edu.classroom.realtime.application.RoundStatisticsProvider;
import edu.classroom.realtime.application.RtcSignalingRelay;
import edu.classroom.realtime.domain.GatewaySession;
import edu.classroom.realtime.domain.WireEnvelope;
import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.event.EventAppender;
import edu.classroom.shared.event.EventType;
import edu.classroom.shared.transaction.ClassroomWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * 2026-12-18 联调清单 C1/C2 固定事件序号自测套件（真实 MySQL 8 + 真实 A 快照 + 真实 B 统计提供器）。
 * 可单类复跑：mvnw -B -ntp -Pintegration verify -Dit.test=RealtimeSelfTestIT
 * 预期序号表与 H 演练步骤见 docs/test-reports/c-realtime-selftest-and-drill.md。
 */
class RealtimeSelfTestIT extends ClassroomIntegrationSupport {
    @Autowired RoomAccess access;
    @Autowired RoomEventRepository roomEvents;
    @Autowired EventCatchupService catchup;
    @Autowired RoundStatisticsProvider statisticsProvider;
    @Autowired EventAppender appender;
    @Autowired ClassroomWriter writer;

    private TestClock clock;
    private QueueExecutor executor;
    private List<Runnable> timers;
    private List<Instant> deadlines;
    private SimpleMeterRegistry meters;
    private RoomWakeupDispatcher dispatcher;
    private RoomWebSocketHandler handler;
    private ReplayFixtures fixtures;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUpGateway() {
        clock = new TestClock();
        executor = new QueueExecutor();
        timers = new ArrayList<>();
        deadlines = new ArrayList<>();
        meters = new SimpleMeterRegistry();
        dispatcher = new RoomWakeupDispatcher();
        var sessions = mock(GatewaySessionVerifier.class);
        when(sessions.valid(any())).thenReturn(true);
        var registry = new RealtimeConnectionRegistry(meters, "app-a");
        var properties = new RealtimeProperties();
        properties.setRedisEnabled(false);
        var presence = new PresenceService(new RedisFallback(mock(StringRedisTemplate.class), properties, clock), clock);
        ObjectProvider<RoundStatisticsProvider> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(statisticsProvider);
        TaskScheduler scheduler = mock(TaskScheduler.class);
        doAnswer(invocation -> {
            timers.add(invocation.getArgument(0));
            deadlines.add(invocation.getArgument(1));
            return null;
        }).when(scheduler).schedule(any(Runnable.class), any(Instant.class));
        handler = new RoomWebSocketHandler(mapper, sessions, access, roomEvents, catchup, dispatcher, registry,
                presence, mock(RtcSignalingRelay.class), provider, executor, scheduler, clock, "app-a",
                new RoomSessionRevoker(registry),
                new PresenceNotifier(mock(RabbitTemplate.class), mapper, registry, sessions, access, clock, "app-a"));
        fixtures = new ReplayFixtures(jdbc, mapper, transactions, writer, appender);
    }

    @AfterEach
    void tearDownMeters() {
        meters.close();
    }

    /**
     * C1 固定序号（1..40）：
     * - 序号 1 ROOM_STARTED，2 ROUND_OPENED，3 s1 作答（对），4 s2 作答（错，对 s1 不可见），5 s2 举手（对 s1 不可见）；
     * - 校验空可见批次（afterSeq=3 -> throughSeq=5）在 WS 与 API-41 均推进游标；
     * - 校验重复 wakeup（3/4/5/5）不重复发批、不重复累加统计；
     * - 校验序号 6..38（33 批未确认）触发 4408 后，重读真实 API-22 快照（throughSeq=38）再重订，仅接收 39..40。
     */
    @Test
    void c1FixedSequenceEmptyBatchDuplicateWakeupAnd4408SnapshotRecovery() throws Exception {
        JsonNode created = createRoom(5);
        String roomId = created.path("roomId").asText();
        member(roomId, student, "JOINED");
        member(roomId, otherStudent, "JOINED");
        JsonNode started = data(write(HttpMethod.POST, "/rooms/" + roomId + "/start", teacher,
                Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isOk()));
        assertThat(seq(roomId)).isEqualTo(1);

        String kp = fixtures.knowledgePoint(teacher.userId(), "C1游标与恢复");
        String q = fixtures.question(teacher.userId(), kp, "C1固定序号样例题", "2026-12-18 09:00:00");
        String roundId = fixtures.round(roomId, q, List.of(student.userId(), otherStudent.userId()), null);
        fixtures.open(roomId, roundId);
        fixtures.answer(roomId, roundId, student.userId(), List.of("a"), true);
        fixtures.answer(roomId, roundId, otherStudent.userId(), List.of("b"), false);
        String otherHandId = fixtures.hand(roomId, otherStudent.userId(), 1);
        assertThat(seq(roomId)).isEqualTo(5);

        // 1) 空可见批次推进游标：对 student 而言序号 4、5 全部不可见，但 throughSeq 与 scannedThroughSeq 均推进至 5。
        var studentEmpty = connect(student);
        command(studentEmpty, "subscribe", roomId, Map.of("afterSeq", "3"));
        assertThat(messages(studentEmpty, "events.batch")).singleElement().satisfies(batch -> {
            assertThat(batch.at("/payload/fromSeq").asText()).isEqualTo("3");
            assertThat(batch.at("/payload/throughSeq").asText()).isEqualTo("5");
            assertThat(batch.at("/payload/events")).isEmpty();
        });
        command(studentEmpty, "ack", roomId, Map.of("throughSeq", "5"));
        assertThat(last(studentEmpty).path("type").asText()).isEqualTo("command.ack");

        var httpEmpty = data(mvc.perform(get("/api/v1/rooms/" + roomId + "/events")
                        .with(as(student)).param("afterSeq", "3").param("untilSeq", "5"))
                .andExpect(status().isOk()));
        assertThat(httpEmpty.path("events")).isEmpty();
        assertThat(httpEmpty.path("scannedThroughSeq").asText()).isEqualTo("5");
        assertThat(httpEmpty.path("hasMore").asBoolean()).isFalse();

        // 2) 重复通知不重复计数：教师追到 5 后多次重复唤醒 3/4/5，不重发事件批次，统计保持 2 份提交 / 1 份正确。
        var teacherClient = connect(teacher);
        command(teacherClient, "subscribe", roomId, Map.of("afterSeq", "0"));
        assertThat(messages(teacherClient, "events.batch")).singleElement().satisfies(batch -> {
            assertThat(batch.at("/payload/fromSeq").asText()).isEqualTo("0");
            assertThat(batch.at("/payload/throughSeq").asText()).isEqualTo("5");
            assertThat(batch.at("/payload/events")).hasSize(5);
        });
        command(teacherClient, "ack", roomId, Map.of("throughSeq", "5"));
        for (String duplicateSeq : List.of("3", "4", "5", "5")) {
            dispatcher.wakeup(roomId, duplicateSeq);
            executor.drain();
        }
        assertThat(messages(teacherClient, "events.batch")).hasSize(1);
        runPendingTimers();
        var teacherStats = messages(teacherClient, "stats.updated");
        assertThat(teacherStats).singleElement().satisfies(frame -> {
            assertThat(frame.at("/payload/roundId").asText()).isEqualTo(roundId);
            assertThat(frame.at("/payload/throughSeq").asText()).isEqualTo("5");
            assertThat(frame.at("/payload/submittedCount").asInt()).isEqualTo(2);
            assertThat(frame.at("/payload/correctCount").asInt()).isEqualTo(1);
        });
        command(teacherClient, "unsubscribe", roomId, Map.of());
        command(studentEmpty, "unsubscribe", roomId, Map.of());

        // 3) 慢连接不确认导致 33 批溢出触发 4408 -> 重读真实 API-22 快照 -> 从 throughSeq=38 续订，仅接收 39/40。
        var slow = connect(student);
        command(slow, "subscribe", roomId, Map.of("afterSeq", "5"));
        for (int currentSeq = 6; currentSeq <= 38; currentSeq++) {
            if (currentSeq % 2 == 0) {
                appendRoomUpdated(roomId, started);
            } else {
                appendEvent(roomId, EventType.HAND_CANCELLED,
                        Map.of("handId", otherHandId, "userId", otherStudent.userId()));
            }
            assertThat(seq(roomId)).isEqualTo(currentSeq);
            dispatcher.wakeup(roomId, Integer.toString(currentSeq));
            executor.drain();
        }
        assertThat(messages(slow, "events.batch")).hasSize(32);
        assertThat(messages(slow, "events.batch").get(31).at("/payload/throughSeq").asText()).isEqualTo("37");
        assertThat(messages(slow, "sync.required")).singleElement().satisfies(sync -> {
            assertThat(sync.at("/payload/reason").asText()).isEqualTo("BUFFER_OVERFLOW");
            assertThat(sync.at("/payload/snapshotUrl").asText()).isEqualTo("/api/v1/rooms/" + roomId + "/snapshot");
        });
        assertThat(slow.closed.get()).isNotNull();
        assertThat(slow.closed.get().getCode()).isEqualTo(4408);

        // 重读真实 API-22 快照，核对快照上界 38 且公布前答案仍脱敏。
        JsonNode snapshot = data(mvc.perform(get("/api/v1/rooms/" + roomId + "/snapshot").with(as(student)))
                .andExpect(status().isOk()));
        assertThat(snapshot.path("throughSeq").asText()).isEqualTo("38");
        assertThat(snapshot.at("/room/joinCode").isNull()).isTrue();
        assertThat(snapshot.at("/activeRound/roundId").asText()).isEqualTo(roundId);
        assertThat(snapshot.at("/activeRound/solution").isNull()).isTrue();
        assertThat(snapshot.at("/myAnswer/isCorrect").isNull()).isTrue();

        var recovered = connect(student);
        command(recovered, "subscribe", roomId, Map.of("afterSeq", snapshot.path("throughSeq").asText()));
        assertThat(messages(recovered, "subscribed")).singleElement()
                .satisfies(reply -> assertThat(reply.at("/payload/headSeq").asText()).isEqualTo("38"));
        assertThat(messages(recovered, "events.batch")).isEmpty();

        fixtures.close(roomId, roundId);
        fixtures.reveal(roomId, roundId);
        assertThat(seq(roomId)).isEqualTo(40);
        dispatcher.wakeup(roomId, "40");
        executor.drain();

        assertThat(messages(recovered, "events.batch")).singleElement().satisfies(batch -> {
            assertThat(batch.at("/payload/fromSeq").asText()).isEqualTo("38");
            assertThat(batch.at("/payload/throughSeq").asText()).isEqualTo("40");
            assertThat(batch.at("/payload/events")).hasSize(2);
            assertThat(batch.at("/payload/events/0/roomSeq").asText()).isEqualTo("39");
            assertThat(batch.at("/payload/events/0/type").asText()).isEqualTo("ROUND_CLOSED");
            assertThat(batch.at("/payload/events/1/roomSeq").asText()).isEqualTo("40");
            assertThat(batch.at("/payload/events/1/type").asText()).isEqualTo("ROUND_REVEALED");
            assertThat(batch.at("/payload/events/1/payload/solution/correctOptionIds/0").asText()).isEqualTo("a");
        });
        command(recovered, "ack", roomId, Map.of("throughSeq", "40"));
        assertThat(last(recovered).path("type").asText()).isEqualTo("command.ack");
        assertThat(recovered.closed.get()).isNull();
    }

    /**
     * C2 固定序号（1..7）：
     * - 序号 1 ROOM_STARTED，2 ROUND_OPENED（3 名有资格学生），3/4/5 三名学生连续作答（a/b/a），6 ROUND_CLOSED，7 ROUND_REVEALED；
     * - 校验 100ms 合并窗口将 3/4/5 三次作答与重复唤醒合并为 1 次 stats.updated 推送给全部教师连接（学生不接收）；
     * - 核对 roundId、throughSeq、submittedCount、correctCount、optionCounts 与真实 API-31 完全一致。
     */
    @Test
    void c2CoalescedStatsUpdatedPushMatchesRoundAndThroughSeqAcrossMultipleAnswers() throws Exception {
        SessionUser thirdStudent = user("STUDENT");
        String roomId = createRoom(5).path("roomId").asText();
        member(roomId, student, "JOINED");
        member(roomId, otherStudent, "JOINED");
        member(roomId, thirdStudent, "JOINED");
        write(HttpMethod.POST, "/rooms/" + roomId + "/start", teacher,
                Map.of("expectedVersion", 1), UUID.randomUUID()).andExpect(status().isOk());
        assertThat(seq(roomId)).isEqualTo(1);

        String kp = fixtures.knowledgePoint(teacher.userId(), "C2统计合并推送");
        String q = fixtures.question(teacher.userId(), kp, "C2固定事件统计题", "2026-12-18 10:00:00");
        String roundId = fixtures.round(roomId, q,
                List.of(student.userId(), otherStudent.userId(), thirdStudent.userId()), null);
        fixtures.open(roomId, roundId);
        assertThat(seq(roomId)).isEqualTo(2);

        var teacherTabA = connect(teacher);
        var teacherTabB = connect(teacher);
        var studentClient = connect(student);
        command(teacherTabA, "subscribe", roomId, Map.of("afterSeq", "0"));
        command(teacherTabB, "subscribe", roomId, Map.of("afterSeq", "0"));
        command(studentClient, "subscribe", roomId, Map.of("afterSeq", "0"));
        command(teacherTabA, "ack", roomId, Map.of("throughSeq", "2"));
        command(teacherTabB, "ack", roomId, Map.of("throughSeq", "2"));
        command(studentClient, "ack", roomId, Map.of("throughSeq", "2"));

        // 触发开题后首个 100ms 统计窗口，验证 0 份作答时 throughSeq=2、correctRate=null。
        assertThat(timers).hasSize(1);
        assertThat(deadlines).containsExactly(clock.instant().plusMillis(100));
        runPendingTimers();
        for (var tab : List.of(teacherTabA, teacherTabB)) {
            assertThat(messages(tab, "stats.updated")).hasSize(1);
            var initial = messages(tab, "stats.updated").get(0).path("payload");
            assertThat(initial.path("roundId").asText()).isEqualTo(roundId);
            assertThat(initial.path("throughSeq").asText()).isEqualTo("2");
            assertThat(initial.path("eligibleCount").asInt()).isEqualTo(3);
            assertThat(initial.path("submittedCount").asInt()).isZero();
            assertThat(initial.path("correctRate").isNull()).isTrue();
        }
        assertThat(messages(studentClient, "stats.updated")).isEmpty();

        // 在同一 100ms 合并窗口内连续产生序号 3/4/5 三条作答 + 重复唤醒，只调度 1 次统计回调。
        fixtures.answer(roomId, roundId, student.userId(), List.of("a"), true);
        dispatcher.wakeup(roomId, "3"); executor.drain();
        fixtures.answer(roomId, roundId, otherStudent.userId(), List.of("b"), false);
        dispatcher.wakeup(roomId, "4"); executor.drain();
        fixtures.answer(roomId, roundId, thirdStudent.userId(), List.of("a"), true);
        dispatcher.wakeup(roomId, "5"); executor.drain();
        dispatcher.wakeup(roomId, "5"); executor.drain();
        assertThat(seq(roomId)).isEqualTo(5);
        assertThat(timers).hasSize(1);

        runPendingTimers();
        JsonNode api31 = data(mvc.perform(get("/api/v1/rooms/" + roomId + "/rounds/" + roundId + "/statistics")
                        .with(as(teacher)).param("minSeq", "5"))
                .andExpect(status().isOk()));

        for (var tab : List.of(teacherTabA, teacherTabB)) {
            assertThat(messages(tab, "stats.updated")).hasSize(2);
            var merged = messages(tab, "stats.updated").get(1).path("payload");
            assertThat(merged.path("roundId").asText()).isEqualTo(roundId);
            assertThat(merged.path("throughSeq").asText()).isEqualTo("5");
            assertThat(merged.path("eligibleCount").asInt()).isEqualTo(3);
            assertThat(merged.path("submittedCount").asInt()).isEqualTo(3);
            assertThat(merged.path("correctCount").asInt()).isEqualTo(2);
            assertThat(merged.path("unansweredCount").asInt()).isZero();
            assertThat(merged.path("optionCounts")).hasSize(2);
            assertThat(merged.at("/optionCounts/0/optionId").asText()).isEqualTo("a");
            assertThat(merged.at("/optionCounts/0/count").asInt()).isEqualTo(2);
            assertThat(merged.at("/optionCounts/1/optionId").asText()).isEqualTo("b");
            assertThat(merged.at("/optionCounts/1/count").asInt()).isEqualTo(1);
            // 与真实 API-31 返回结构与数值保持一致。
            assertThat(merged.path("roundId").asText()).isEqualTo(api31.path("roundId").asText());
            assertThat(merged.path("throughSeq").asText()).isEqualTo(api31.path("throughSeq").asText());
            assertThat(merged.path("submittedCount").asInt()).isEqualTo(api31.path("submittedCount").asInt());
            assertThat(merged.path("correctCount").asInt()).isEqualTo(api31.path("correctCount").asInt());
            assertThat(merged.path("optionCounts")).isEqualTo(api31.path("optionCounts"));
        }
        assertThat(messages(studentClient, "stats.updated")).isEmpty();

        // 截止与公布（序号 6、7）进入下一个 100ms 窗口，覆盖序号推进至 7 且统计人数不变。
        fixtures.close(roomId, roundId);
        dispatcher.wakeup(roomId, "6"); executor.drain();
        fixtures.reveal(roomId, roundId);
        dispatcher.wakeup(roomId, "7"); executor.drain();
        assertThat(seq(roomId)).isEqualTo(7);
        assertThat(timers).hasSize(1);

        runPendingTimers();
        for (var tab : List.of(teacherTabA, teacherTabB)) {
            assertThat(messages(tab, "stats.updated")).hasSize(3);
            var afterReveal = messages(tab, "stats.updated").get(2).path("payload");
            assertThat(afterReveal.path("roundId").asText()).isEqualTo(roundId);
            assertThat(afterReveal.path("throughSeq").asText()).isEqualTo("7");
            assertThat(afterReveal.path("submittedCount").asInt()).isEqualTo(3);
            assertThat(afterReveal.path("correctCount").asInt()).isEqualTo(2);
        }
        assertThat(messages(studentClient, "stats.updated")).isEmpty();
    }

    private void appendRoomUpdated(String roomId, JsonNode roomJson) {
        appendEvent(roomId, EventType.ROOM_UPDATED, Map.of("room", roomJson));
    }

    private void appendEvent(String roomId, EventType type, Object payload) {
        UUID id = UUID.fromString(roomId);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            writer.lock(id);
            appender.append(id, type, payload);
        });
    }

    private void runPendingTimers() {
        var batch = List.copyOf(timers);
        timers.clear();
        deadlines.clear();
        for (Runnable task : batch) {
            task.run();
            executor.drain();
        }
    }

    private Client connect(SessionUser user) throws Exception {
        var socket = mock(WebSocketSession.class);
        var context = new GatewaySession(UUID.randomUUID().toString(), user, clock.instant().plusSeconds(3600));
        var client = new Client(socket, context);
        String id = UUID.randomUUID().toString();
        when(socket.getId()).thenReturn(id);
        when(socket.isOpen()).thenAnswer(invocation -> client.closed.get() == null);
        when(socket.getAttributes()).thenReturn(Map.of(GatewaySession.ATTRIBUTE, context));
        doAnswer(invocation -> {
            TextMessage text = invocation.getArgument(0);
            client.messages.add(mapper.readTree(text.getPayload()));
            return null;
        }).when(socket).sendMessage(any(TextMessage.class));
        doAnswer(invocation -> {
            client.closed.compareAndSet(null, invocation.getArgument(0));
            return null;
        }).when(socket).close(any(CloseStatus.class));
        handler.afterConnectionEstablished(socket);
        return client;
    }

    private void command(Client client, String type, String roomId, Map<String, Object> payload) throws Exception {
        var envelope = new WireEnvelope(1, type, UUID.randomUUID().toString(), null, roomId,
                clock.instant(), mapper.valueToTree(payload));
        handler.handleMessage(client.socket, new TextMessage(mapper.writeValueAsString(envelope)));
        executor.drain();
    }

    private List<JsonNode> messages(Client client, String type) {
        return client.messages.stream().filter(m -> m.path("type").asText().equals(type)).toList();
    }

    private JsonNode last(Client client) {
        return client.messages.get(client.messages.size() - 1);
    }

    private static final class Client {
        private final WebSocketSession socket;
        private final GatewaySession context;
        private final List<JsonNode> messages = new ArrayList<>();
        private final AtomicReference<CloseStatus> closed = new AtomicReference<>();

        private Client(WebSocketSession socket, GatewaySession context) {
            this.socket = socket;
            this.context = context;
        }
    }

    private static final class QueueExecutor implements Executor {
        private final ArrayDeque<Runnable> queue = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            queue.addLast(command);
        }

        private void drain() {
            while (!queue.isEmpty()) {
                queue.removeFirst().run();
            }
        }
    }
}
