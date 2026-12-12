package edu.classroom.observability;

import static org.assertj.core.api.Assertions.assertThat;

import edu.classroom.observability.ObservabilityModels.ClockMode;
import edu.classroom.observability.ObservabilityModels.TelemetryKind;
import edu.classroom.realtime.TestClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * 看板 P99 口径：升序第 ceil(0.99×N) 个样本；空窗口返回 null 而不是 0。
 * 这里用 redis=null 走本地降级窗口，覆盖算法本身；跨实例聚合由 Redis 路径承担。
 */
class MetricWindowStoreTest {
    private final TestClock clock = new TestClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MetricWindowStore store = new MetricWindowStore(null, clock, meters, "test-instance");
    private final UUID roomId = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private final UUID otherRoom = UUID.fromString("99999999-9999-4999-8999-999999999999");

    @Test
    void anEmptyWindowReportsZeroSamplesAndNullP99() {
        var window = store.snapshot(roomId, TelemetryKind.ANSWER_RENDER);

        assertThat(window.sampleCount()).isZero();
        assertThat(window.p99Ms()).isNull();
        assertThat(window.observedAt()).isEqualTo(clock.instant());
    }

    @Test
    void p99UsesTheCeilingOfTheSortedSamples() {
        for (int i = 1; i <= 100; i++) {
            store.record(roomId, TelemetryKind.ANSWER_RENDER, i, ClockMode.SAME_CLOCK);
        }

        var window = store.snapshot(roomId, TelemetryKind.ANSWER_RENDER);

        assertThat(window.sampleCount()).isEqualTo(100);
        // ceil(0.99×100)=99，取升序第 99 个样本。
        assertThat(window.p99Ms()).isEqualTo(99.0);
    }

    @Test
    void samplesOlderThanTheFiveMinuteWindowAreDropped() {
        store.record(roomId, TelemetryKind.HAND_RENDER, 120, ClockMode.SAME_CLOCK);

        clock.advance(Duration.ofMinutes(5).plusSeconds(1));

        var window = store.snapshot(roomId, TelemetryKind.HAND_RENDER);
        assertThat(window.sampleCount()).isZero();
        assertThat(window.p99Ms()).isNull();
    }

    @Test
    void samplesInsideTheWindowSurvive() {
        store.record(roomId, TelemetryKind.HAND_RENDER, 120, ClockMode.SAME_CLOCK);

        clock.advance(Duration.ofMinutes(4));

        assertThat(store.snapshot(roomId, TelemetryKind.HAND_RENDER).sampleCount()).isEqualTo(1);
    }

    @Test
    void kindsKeepSeparateWindows() {
        store.record(roomId, TelemetryKind.ANSWER_RENDER, 200, ClockMode.SAME_CLOCK);

        assertThat(store.snapshot(roomId, TelemetryKind.ANSWER_RENDER).sampleCount()).isEqualTo(1);
        assertThat(store.snapshot(roomId, TelemetryKind.HAND_RENDER).sampleCount()).isZero();
        assertThat(store.snapshot(roomId, TelemetryKind.RECOVERY).p99Ms()).isNull();
    }

    /** 看板只显示本课堂指标，其他课堂的样本不能混进来。 */
    @Test
    void roomsKeepSeparateWindows() {
        store.record(roomId, TelemetryKind.ANSWER_RENDER, 200, ClockMode.SAME_CLOCK);

        assertThat(store.snapshot(otherRoom, TelemetryKind.ANSWER_RENDER).sampleCount()).isZero();
        assertThat(store.snapshot(roomId, TelemetryKind.ANSWER_RENDER).sampleCount()).isEqualTo(1);
    }

    @Test
    void subMillisecondPrecisionIsPreserved() {
        store.record(roomId, TelemetryKind.ANSWER_RENDER, 185.5, ClockMode.SAME_CLOCK);

        assertThat(store.snapshot(roomId, TelemetryKind.ANSWER_RENDER).p99Ms()).isEqualTo(185.5);
    }

    @Test
    void histogramsUseTheContractMetricNamesAndTags() {
        store.record(roomId, TelemetryKind.ANSWER_RENDER, 185, ClockMode.SAME_CLOCK);
        store.record(roomId, TelemetryKind.HAND_RENDER, 90, ClockMode.CALIBRATED);
        store.record(roomId, TelemetryKind.RECOVERY, 1200, ClockMode.SAME_CLOCK);

        assertThat(meters.get("classroom_answer_to_render_seconds")
                .tag("scenario", "client").tag("clock_mode", "SAME_CLOCK").timer().count()).isEqualTo(1);
        assertThat(meters.get("classroom_hand_to_render_seconds")
                .tag("scenario", "client").tag("clock_mode", "CALIBRATED").timer().count()).isEqualTo(1);
        assertThat(meters.get("classroom_recovery_seconds")
                .tag("fault_type", "client_reported").timer().count()).isEqualTo(1);
    }
}
