package edu.classroom.realtime.application;

import java.time.Clock;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class RedisFallback {
    private static final Logger LOG = LoggerFactory.getLogger(RedisFallback.class);
    private final StringRedisTemplate redis;
    private final RealtimeProperties properties;
    private final Clock clock;
    private volatile long retryAt;

    public RedisFallback(StringRedisTemplate redis, RealtimeProperties properties, Clock clock) {
        this.redis = redis;
        this.properties = properties;
        this.clock = clock;
    }

    public <T> Result<T> execute(Function<StringRedisTemplate, T> operation) {
        if (!properties.isRedisEnabled() || clock.millis() < retryAt) {
            return new Result<>(false, null);
        }
        try {
            return new Result<>(true, operation.apply(redis));
        } catch (RuntimeException e) {
            synchronized (this) {
                if (clock.millis() >= retryAt) {
                    LOG.warn("Realtime Redis unavailable; using bounded local state");
                    retryAt = clock.millis() + 5000;
                }
            }
            return new Result<>(false, null);
        }
    }

    public record Result<T>(boolean available, T value) {
    }
}
