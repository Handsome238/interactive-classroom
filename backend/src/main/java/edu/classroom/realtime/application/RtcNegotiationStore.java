package edu.classroom.realtime.application;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class RtcNegotiationStore {
    private static final DefaultRedisScript<String> OFFER = new DefaultRedisScript<>("""
        local current = redis.call('GET', KEYS[1])
        if current then
          local expiry = tonumber(string.match(current, '|(%d+)$'))
          if expiry and expiry > tonumber(ARGV[2]) then return current end
        end
        redis.call('SET', KEYS[1], ARGV[1] .. '|' .. ARGV[2], 'PX', ARGV[3])
        return ARGV[1] .. '|' .. ARGV[2]
        """, String.class);
    private final RedisFallback redis;
    private final Clock clock;
    private final ConcurrentHashMap<String, Negotiation> local = new ConcurrentHashMap<>();

    public RtcNegotiationStore(RedisFallback redis, Clock clock) { this.redis = redis; this.clock = clock; }

    public synchronized boolean offer(String call, String negotiation, Instant expiresAt) {
        local.entrySet().removeIf(entry -> !clock.instant().isBefore(entry.getValue().expiresAt));
        if (local.size() >= 10_000 && !local.containsKey(call)) {
            local.entrySet().stream().min(Comparator.comparing(entry -> entry.getValue().expiresAt))
                    .ifPresent(entry -> local.remove(entry.getKey(), entry.getValue()));
        }
        var previous = local.get(call);
        if (previous == null || !previous.expiresAt.isAfter(expiresAt)) {
            local.put(call, new Negotiation(negotiation, expiresAt));
        }
        var result = redis.execute(template -> template.execute(OFFER, List.of("classroom:rtc:negotiation:" + call),
                negotiation, Long.toString(expiresAt.toEpochMilli()), Long.toString(Math.max(1, expiresAt.toEpochMilli() - clock.millis()))));
        return result.available() && result.value() != null ? result.value().startsWith(negotiation + "|")
                : local.get(call).id.equals(negotiation);
    }

    public boolean matches(String call, String negotiation) {
        var result = redis.execute(template -> template.opsForValue().get("classroom:rtc:negotiation:" + call));
        if (result.available()) {
            return result.value() != null && result.value().startsWith(negotiation + "|");
        }
        var stored = local.get(call);
        return stored != null && clock.instant().isBefore(stored.expiresAt) && stored.id.equals(negotiation);
    }

    private record Negotiation(String id, Instant expiresAt) { }
}
