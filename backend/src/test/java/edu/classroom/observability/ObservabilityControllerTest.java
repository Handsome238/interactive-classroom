package edu.classroom.observability;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import edu.classroom.identity.CurrentUser;
import edu.classroom.identity.SessionUser;
import edu.classroom.observability.ObservabilityModels.*;
import edu.classroom.realtime.TestClock;
import edu.classroom.realtime.application.*;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ObservabilityControllerTest {
    @Test
    void sessionsOfTheSameTeacherHaveSeparateDashboardAndTelemetryBudgets() {
        var clock = new TestClock();
        var properties = new RealtimeProperties();
        properties.setRedisEnabled(false);
        var limits = new RateLimitService(new RedisFallback(null, properties, clock), clock);
        var current = mock(CurrentUser.class);
        var teacher = new SessionUser(UUID.randomUUID().toString(), "教师", "TEACHER");
        when(current.teacher()).thenReturn(teacher);
        when(current.require()).thenReturn(teacher);
        var service = mock(ObservabilityService.class);
        when(service.telemetry(any(), any(), any(), any())).thenReturn(
                new IdempotencyExecutor.Result(JsonNodeFactory.instance.objectNode(), false));
        var controller = new ObservabilityController(current, service, limits);
        var room = UUID.randomUUID();
        var first = new MockHttpSession();
        var second = new MockHttpSession();
        controller.observability(room, first);
        assertThatThrownBy(() -> controller.observability(room, first)).isInstanceOf(RateLimitedException.class);
        controller.observability(room, second);

        var input = new TelemetryInput(TelemetryKind.RECOVERY, "sample", 12d, ClockMode.SAME_CLOCK, clock.instant());
        for (int i = 0; i < 5; i++) controller.telemetry(room, first, UUID.randomUUID(), input);
        assertThatThrownBy(() -> controller.telemetry(room, first, UUID.randomUUID(), input))
                .isInstanceOf(RateLimitedException.class);
        controller.telemetry(room, second, UUID.randomUUID(), input);
    }
}
