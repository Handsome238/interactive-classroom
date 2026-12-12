package edu.classroom.observability;

import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 健康应用实例数：每个实例周期性写入带 TTL 的存活键，查询时只统计未过期的实例。
 *
 * <p>用集合记录实例 id 而不是扫描键空间，避免在 Redis 上执行 KEYS。
 * 实例 id 由部署配置提供，数量等于部署的实例数，因此集合增长有界。
 */
@Component
public class InstanceRegistry {
    static final String MEMBERS_KEY = "classroom:instances";
    private static final String ALIVE_PREFIX = "classroom:instance:";
    private static final Duration ALIVE_TTL = Duration.ofSeconds(30);

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final String instanceId;

    public InstanceRegistry(StringRedisTemplate redis, Clock clock, @Value("${app.instance-id}") String instanceId) {
        this.redis = redis;
        this.clock = clock;
        this.instanceId = instanceId;
    }

    @Scheduled(initialDelayString = "${app.observability.instance-heartbeat-ms:5000}",
            fixedDelayString = "${app.observability.instance-heartbeat-ms:5000}")
    public void heartbeat() {
        try {
            redis.opsForSet().add(MEMBERS_KEY, instanceId);
            redis.opsForValue().set(ALIVE_PREFIX + instanceId, Long.toString(clock.millis()), ALIVE_TTL);
        } catch (DataAccessException unavailable) {
            // 在线观测允许随 Redis 故障降级；课堂事实仍以 MySQL 为准。
        }
    }

    /** Redis 不可用时只能确认本实例正在服务，返回 1 而不是 0。 */
    public int healthyCount() {
        try {
            var members = redis.opsForSet().members(MEMBERS_KEY);
            if (members == null || members.isEmpty()) {
                return 1;
            }
            var keys = members.stream().map(id -> ALIVE_PREFIX + id).toList();
            var values = redis.opsForValue().multiGet(keys);
            if (values == null) {
                return 1;
            }
            int alive = 0;
            for (String value : values) {
                if (value != null) {
                    alive++;
                }
            }
            return Math.max(alive, 1);
        } catch (DataAccessException unavailable) {
            return 1;
        }
    }
}
