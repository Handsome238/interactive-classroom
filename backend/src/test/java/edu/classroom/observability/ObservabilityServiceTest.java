package edu.classroom.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.classroom.RoomPresence;
import edu.classroom.identity.SessionUser;
import edu.classroom.observability.ObservabilityModels.ClockMode;
import edu.classroom.observability.ObservabilityModels.TelemetryInput;
import edu.classroom.observability.ObservabilityModels.TelemetryKind;
import edu.classroom.realtime.TestClock;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class ObservabilityServiceTest {
    private final TestClock clock = new TestClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ObservabilityRepository repository = mock(ObservabilityRepository.class);
    private final RoomAccess access = mock(RoomAccess.class);
    private final RoomPresence presence = mock(RoomPresence.class);
    private final InstanceRegistry instances = mock(InstanceRegistry.class);
    private final IdempotencyExecutor idempotency = mock(IdempotencyExecutor.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final MetricWindowStore windows = new MetricWindowStore(null, clock, meters, "test-instance");
    private final ObservabilityService service = new ObservabilityService(repository, access, presence,
            instances, windows, idempotency, mapper, clock);

    private final UUID roomId = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private final SessionUser teacher = new SessionUser("22222222-2222-4222-8222-222222222222", "教师演示", "TEACHER");

    @Test
    void snapshotAggregatesRoomScopedCountsAndWindows() {
        when(repository.outbox(roomId)).thenReturn(new ObservabilityRepository.OutboxState(3, 1500));
        when(repository.lastCommittedSeq(roomId)).thenReturn("42");
        when(repository.joinedUserIds(roomId)).thenReturn(List.of("a", "b", "c"));
        when(presence.online(eq(roomId), anyList(), any(Instant.class)))
                .thenReturn(Map.of("a", true, "b", false));
        when(instances.healthyCount()).thenReturn(2);
        windows.record(roomId, TelemetryKind.ANSWER_RENDER, 980, ClockMode.SAME_CLOCK);

        var result = service.snapshot(roomId, teacher);

        assertThat(result.roomId()).isEqualTo(roomId);
        assertThat(result.healthyAppInstances()).isEqualTo(2);
        assertThat(result.onlineStudents()).isEqualTo(1);
        assertThat(result.pendingOutbox()).isEqualTo(3);
        assertThat(result.oldestPendingAgeMs()).isEqualTo(1500);
        assertThat(result.lastCommittedSeq()).isEqualTo("42");
        assertThat(result.answerToRender().sampleCount()).isEqualTo(1);
        assertThat(result.answerToRender().p99Ms()).isEqualTo(980.0);
        assertThat(result.handToRender().sampleCount()).isZero();
        assertThat(result.handToRender().p99Ms()).isNull();
        assertThat(result.recovery().p99Ms()).isNull();
        assertThat(result.generatedAt()).isEqualTo(clock.instant());
        verify(access).requireTeacher(roomId, teacher);
    }

    @Test
    void telemetryRecordsExactlyOneSampleThroughTheIdempotentPath() {
        var student = new SessionUser("33333333-3333-4333-8333-333333333333", "学生演示", "STUDENT");
        var key = UUID.fromString("44444444-4444-4444-8444-444444444444");
        var input = new TelemetryInput(TelemetryKind.ANSWER_RENDER, "demo_request_001", 185.0,
                ClockMode.SAME_CLOCK, Instant.parse("2026-12-03T00:00:00Z"));
        when(idempotency.execute(any(), eq("POST"), contains("/telemetry"), eq(key), any(), any()))
                .thenAnswer(invocation -> {
                    Supplier<?> action = invocation.getArgument(5);
                    action.get();
                    return new IdempotencyExecutor.Result(mapper.createObjectNode(), false);
                });

        service.telemetry(roomId, student, key, input);

        assertThat(windows.snapshot(roomId, TelemetryKind.ANSWER_RENDER).sampleCount()).isEqualTo(1);
        assertThat(windows.snapshot(roomId, TelemetryKind.ANSWER_RENDER).p99Ms()).isEqualTo(185.0);
        verify(access).requireMember(roomId, student, true);
    }
}
