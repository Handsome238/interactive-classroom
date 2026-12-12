package edu.classroom.observability;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;

/** API-46/47 的数据模型；字段与 docs/spec/openapi.json 的 Observability、MetricWindow、TelemetryInput 逐项对应。 */
public final class ObservabilityModels {
    private ObservabilityModels() {}

    /** 与 docs/spec/openapi.json 的 TelemetryInput.kind 一致。 */
    public enum TelemetryKind { ANSWER_RENDER, HAND_RENDER, RECOVERY }

    /** 与 docs/spec/openapi.json 的 TelemetryInput.clockMode 一致。 */
    public enum ClockMode { SAME_CLOCK, CALIBRATED }

    /**
     * 客户端上报的观测样本。durationMs 用同一测量时钟取得；CALIBRATED 表示跨端校时后的辅助样本。
     * correlationId 对应请求标识或故障演练标识，用于把样本与日志、对账结果关联。
     */
    public record TelemetryInput(@NotNull TelemetryKind kind,
                                 @NotBlank @Size(min = 1, max = 100) String correlationId,
                                 @NotNull @DecimalMin("0") @DecimalMax("600000") Double durationMs,
                                 @NotNull ClockMode clockMode,
                                 @NotNull Instant sampledAt) {}

    /** 5 分钟窗口内的实测值；无样本时 sampleCount=0 且 p99Ms=null，不把空数据画成 0 毫秒。 */
    public record MetricWindow(int sampleCount, Double p99Ms, Instant observedAt) {}

    /** 教师只读的本课堂演示指标。 */
    public record Observability(UUID roomId,
                                int healthyAppInstances,
                                int onlineStudents,
                                int pendingOutbox,
                                long oldestPendingAgeMs,
                                String lastCommittedSeq,
                                MetricWindow answerToRender,
                                MetricWindow handToRender,
                                MetricWindow recovery,
                                Instant generatedAt) {}

    /** 上报成功没有业务返回值；成功信封的 data 为 {}。 */
    public record Empty() {}
}
