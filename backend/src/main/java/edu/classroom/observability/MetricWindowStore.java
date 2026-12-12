package edu.classroom.observability;

import edu.classroom.observability.ObservabilityModels.ClockMode;
import edu.classroom.observability.ObservabilityModels.MetricWindow;
import edu.classroom.observability.ObservabilityModels.TelemetryKind;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 5 分钟滑动窗口内的观测样本，按课堂与观测类型隔离。
 *
 * <p>窗口写在 Redis 的有序集合里，而不是实例内存：Nginx 按连接分发请求，
 * 上报可能落在 app-a、看板查询可能落在 app-b，只有共享存储才能让两个实例看到同一份样本。
 * 记录同时写入本地窗口，Redis 不可用时用本地窗口降级，并在返回结果里如实反映样本量。
 *
 * <p>Micrometer 直方图服务长期采集；这里只服务看板的一次性查询（5 分钟窗口、每秒最多 1 次）。
 */
@Component
public class MetricWindowStore {
    private static final Duration WINDOW = Duration.ofMinutes(5);
    private static final long WINDOW_MS = WINDOW.toMillis();
    private static final int MAX_SAMPLES = 20_000;
    private static final int TRIM_EVERY = 32;

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final MeterRegistry meters;
    private final String instanceId;
    private final AtomicLong sequence = new AtomicLong();
    private final ConcurrentHashMap<String, Window> local = new ConcurrentHashMap<>();

    public MetricWindowStore(StringRedisTemplate redis, Clock clock, MeterRegistry meters,
                             @Value("${app.instance-id}") String instanceId) {
        this.redis = redis;
        this.clock = clock;
        this.meters = meters;
        this.instanceId = instanceId;
    }

    /** 记录一条样本。样本值以微秒精度写入，避免小数毫秒在往返中被抹平。 */
    public void record(UUID roomId, TelemetryKind kind, double durationMs, ClockMode clockMode) {
        if (durationMs < 0) {
            return;
        }
        long micros = Math.round(durationMs * 1_000);
        long now = clock.millis();
        local.computeIfAbsent(key(roomId, kind), unused -> new Window()).add(now, micros);
        timer(kind, clockMode).record(Duration.ofNanos(micros * 1_000));
        writeRedis(roomId, kind, micros, now);
    }

    /** 无样本时返回 sampleCount=0、p99Ms=null，不把空数据画成 0 毫秒。 */
    public MetricWindow snapshot(UUID roomId, TelemetryKind kind) {
        long now = clock.millis();
        double[] samples = readRedis(roomId, kind, now);
        if (samples == null) {
            samples = local.computeIfAbsent(key(roomId, kind), unused -> new Window())
                    .samples(now - WINDOW_MS);
        }
        return new MetricWindow(samples.length, samples.length == 0 ? null : p99(samples), Instant.ofEpochMilli(now));
    }

    private void writeRedis(UUID roomId, TelemetryKind kind, long micros, long now) {
        if (redis == null) {
            return;
        }
        String key = redisKey(roomId, kind);
        long ticket = sequence.incrementAndGet();
        try {
            redis.opsForZSet().add(key, micros + ":" + instanceId + ":" + ticket, now);
            redis.opsForZSet().removeRangeByScore(key, 0, now - WINDOW_MS - 1);
            redis.expire(key, Duration.ofMillis(WINDOW_MS * 2));
            // 压测可能产生大量样本；按序裁剪只保留窗口内最近的 MAX_SAMPLES 条。
            if (ticket % TRIM_EVERY == 0) {
                Long size = redis.opsForZSet().zCard(key);
                if (size != null && size > MAX_SAMPLES) {
                    redis.opsForZSet().removeRange(key, 0, size - MAX_SAMPLES - 1);
                }
            }
        } catch (DataAccessException unavailable) {
            // 降级到本地窗口；看板仍能显示本实例观察到的样本。
        }
    }

    /** Redis 不可用时返回 null，交给本地窗口降级；Redis 可用但无样本时返回空数组。 */
    private double[] readRedis(UUID roomId, TelemetryKind kind, long now) {
        if (redis == null) {
            return null;
        }
        try {
            var members = redis.opsForZSet().rangeByScore(redisKey(roomId, kind), now - WINDOW_MS, Double.MAX_VALUE);
            if (members == null) {
                return new double[0];
            }
            List<Double> values = new ArrayList<>(members.size());
            for (String member : members) {
                int separator = member.indexOf(':');
                if (separator <= 0) {
                    continue;
                }
                try {
                    values.add(Long.parseLong(member.substring(0, separator)) / 1_000.0);
                } catch (NumberFormatException ignored) {
                    // 损坏的成员按无样本处理，不让一条脏数据影响整窗统计。
                }
            }
            double[] samples = new double[values.size()];
            for (int i = 0; i < samples.length; i++) {
                samples[i] = values.get(i);
            }
            Arrays.sort(samples);
            return samples;
        } catch (DataAccessException unavailable) {
            return null;
        }
    }

    private static String key(UUID roomId, TelemetryKind kind) {
        return roomId + ":" + kind.name();
    }

    private static String redisKey(UUID roomId, TelemetryKind kind) {
        return "classroom:metric:" + roomId + ":" + kind.name();
    }

    private Timer timer(TelemetryKind kind, ClockMode clockMode) {
        return switch (kind) {
            case ANSWER_RENDER -> Timer.builder("classroom_answer_to_render_seconds")
                    .tag("scenario", "client").tag("clock_mode", clockMode.name()).register(meters);
            case HAND_RENDER -> Timer.builder("classroom_hand_to_render_seconds")
                    .tag("scenario", "client").tag("clock_mode", clockMode.name()).register(meters);
            // 客户端上报的恢复样本区分不了故障类型；服务端演练按 fault_type 另行记录。
            case RECOVERY -> Timer.builder("classroom_recovery_seconds")
                    .tag("fault_type", "client_reported").register(meters);
        };
    }

    /** P99 取升序排序后的第 ceil(0.99×N) 个样本，与项目计划书第十章口径一致。 */
    private static double p99(double[] sortedAscending) {
        int index = (int) Math.ceil(0.99 * sortedAscending.length) - 1;
        if (index < 0) index = 0;
        if (index >= sortedAscending.length) index = sortedAscending.length - 1;
        return sortedAscending[index];
    }

    /** 本地降级窗口：按课堂与类型分开保存，按时间淘汰并限制样本上限。 */
    private static final class Window {
        private final ArrayDeque<long[]> samples = new ArrayDeque<>();

        synchronized void add(long at, long micros) {
            while (samples.size() >= MAX_SAMPLES) {
                samples.removeFirst();
            }
            samples.addLast(new long[]{at, micros});
        }

        synchronized double[] samples(long thresholdMillis) {
            while (!samples.isEmpty() && samples.peekFirst()[0] < thresholdMillis) {
                samples.removeFirst();
            }
            double[] values = new double[samples.size()];
            int index = 0;
            for (long[] sample : samples) {
                values[index++] = sample[1] / 1_000.0;
            }
            Arrays.sort(values);
            return values;
        }
    }
}
