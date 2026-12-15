package edu.classroom.answer;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.question.RoundViews;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** Redis 统计缓存：键为 classroom:stats:&lt;roundId&gt;，值含 throughSeq 与全量计数，完整替换不做增量累加。 */
@Component
@ConditionalOnProperty(name = "app.rounds.statistics-cache-enabled", havingValue = "true", matchIfMissing = true)
public class RedisStatisticsStore implements StatisticsStore {
    private static final Logger log = LoggerFactory.getLogger(RedisStatisticsStore.class);
    /** 缓存键前缀；测试与运维需要按同一格式检查键。 */
    public static final String PREFIX = "classroom:stats:";
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final Duration ttl;

    public RedisStatisticsStore(StringRedisTemplate redis, ObjectMapper mapper,
                                @Value("${app.rounds.statistics-cache-ms:10000}") long ttlMs) {
        this.redis = redis; this.mapper = mapper; this.ttl = Duration.ofMillis(ttlMs);
    }

    @Override
    public Optional<RoundViews.Statistics> find(UUID roundId) {
        try {
            String value = redis.opsForValue().get(PREFIX + roundId);
            return value == null ? Optional.empty() : Optional.of(mapper.readValue(value, RoundViews.Statistics.class));
        } catch (RuntimeException | java.io.IOException e) {
            // Redis 不可用或内容不可解析都退化为"未命中"，随后从数据库重算。
            log.debug("statistics cache read failed, falling back to database: {}", e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void save(RoundViews.Statistics statistics) {
        try {
            redis.opsForValue().set(PREFIX + statistics.roundId(), mapper.writeValueAsString(statistics), ttl);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            log.debug("statistics cache write skipped: {}", e.getMessage());
        }
    }
}

