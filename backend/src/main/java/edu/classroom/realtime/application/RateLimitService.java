package edu.classroom.realtime.application;

import edu.classroom.realtime.domain.RateLimitScenario;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class RateLimitService {
    private static final int MAX_KEYS = 10_000;
    private static final DefaultRedisScript<Long> SCRIPT = new DefaultRedisScript<>("""
        local mode, limit, window, burst, now = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3]), tonumber(ARGV[4]), tonumber(ARGV[5])
        if mode == 'bucket' then
          local old = redis.call('HMGET', KEYS[1], 'tokens', 'time')
          local tokens = math.min(burst, tonumber(old[1]) or burst)
          local time = tonumber(old[2]) or now
          tokens = math.min(burst, tokens + math.max(0, now-time)*limit/window)
          local wait = 0
          if tokens < 1 then wait = math.max(1, math.ceil((1-tokens)*window/limit/1000)) else tokens = tokens-1 end
          redis.call('HSET', KEYS[1], 'tokens', tokens, 'time', now)
          redis.call('PEXPIRE', KEYS[1], math.ceil(burst*window/limit)+window)
          return wait
        end
        if mode ~= 'record' then
          for _, key in ipairs(KEYS) do
            if tonumber(redis.call('GET', key) or '0') >= limit then
              return math.max(1, math.ceil(redis.call('PTTL', key)/1000))
            end
          end
        end
        if mode ~= 'check' then
          for _, key in ipairs(KEYS) do
            if redis.call('INCR', key) == 1 then redis.call('PEXPIRE', key, window) end
          end
        end
        return 0
        """, Long.class);
    // 同一 hash slot。每个学生独立检查和扣减原有固定窗口，某人超额不会影响同批其他人。
    private static final DefaultRedisScript<List> ANSWERS = new DefaultRedisScript<>("""
        local waits = {}
        local limit, window = tonumber(ARGV[1]), tonumber(ARGV[2])
        for i, key in ipairs(KEYS) do
          if tonumber(redis.call('GET', key) or '0') >= limit then
            waits[i] = math.max(1, math.ceil(redis.call('PTTL', key)/1000))
          else
            if redis.call('INCR', key) == 1 then redis.call('PEXPIRE', key, window) end
            waits[i] = 0
          end
        end
        return waits
        """, List.class);

    public Map<String, Long> acquireAnswers(List<String> students) {
        if (students.isEmpty()) return Map.of();
        var scenario = RateLimitScenario.ANSWER_SUBMIT;
        var keys = students.stream().map(id -> key(scenario, id)).toList();
        var shadow = keys.stream().map(k -> local(scenario, List.of(k), "consume")).toList();
        var result = redis.execute(template -> template.execute(ANSWERS, keys,
                Integer.toString(scenario.limit()), Long.toString(scenario.windowMs())));
        List<?> waits = result.available() && result.value() != null ? result.value() : shadow;
        var denied = new HashMap<String, Long>();
        for (int i = 0; i < students.size(); i++) {
            long seconds = ((Number) waits.get(i)).longValue();
            if (seconds > 0) denied.put(students.get(i), seconds);
        }
        return denied;
    }

    private final RedisFallback redis;
    private final Clock clock;
    private final ConcurrentHashMap<String, Bucket> local = new ConcurrentHashMap<>();

    public RateLimitService(RedisFallback redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public void acquire(RateLimitScenario scenario, String subject) {
        enforce(scenario, List.of(key(scenario, subject)), scenario == RateLimitScenario.RTC_SIGNALING ? "bucket" : "consume");
    }

    public void checkLogin(String username, String source) {
        enforce(RateLimitScenario.LOGIN_FAILURE, loginKeys(username, source), "check");
    }

    public void recordLoginFailure(String username, String source) {
        enforce(RateLimitScenario.LOGIN_FAILURE, loginKeys(username, source), "record");
    }

    private List<String> loginKeys(String username, String source) {
        return List.of(key(RateLimitScenario.LOGIN_FAILURE, "account:" + username.toLowerCase(Locale.ROOT)),
                key(RateLimitScenario.LOGIN_FAILURE, "source:" + source));
    }

    private void enforce(RateLimitScenario scenario, List<String> keys, String mode) {
        // 本地同时保留影子计数，Redis 故障切换时不清空本实例已观察到的配额。
        long localWait = local(scenario, keys, mode);
        var result = redis.execute(template -> template.execute(SCRIPT, keys, mode, Integer.toString(scenario.limit()),
                Long.toString(scenario.windowMs()), Integer.toString(scenario.burst()), Long.toString(clock.millis())));
        long wait = result.available() && result.value() != null ? result.value() : localWait;
        if (wait > 0) {
            throw new RateLimitedException(wait);
        }
    }

    private synchronized long local(RateLimitScenario scenario, List<String> keys, String mode) {
        long now = clock.millis();
        for (String key : keys) {
            if (!local.containsKey(key)) {
                if (local.size() >= MAX_KEYS) {
                    local.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
                    if (local.size() >= MAX_KEYS) {
                        local.entrySet().stream().filter(entry -> !keys.contains(entry.getKey()))
                                .min(Comparator.comparingLong(entry -> entry.getValue().expiresAt))
                                .ifPresent(entry -> local.remove(entry.getKey(), entry.getValue()));
                    }
                }
                local.put(key, new Bucket(now + scenario.windowMs(), now, scenario.burst()));
            }
        }
        if (mode.equals("bucket")) {
            Bucket bucket = local.get(keys.get(0));
            bucket.tokens = Math.min(scenario.burst(), bucket.tokens + Math.max(0, now - bucket.time) * scenario.limit() / (double) scenario.windowMs());
            bucket.time = now;
            bucket.expiresAt = now + 3000;
            if (bucket.tokens < 1) {
                return Math.max(1, (long) Math.ceil((1 - bucket.tokens) * scenario.windowMs() / scenario.limit() / 1000));
            }
            bucket.tokens--;
            return 0;
        }
        for (String key : keys) {
            Bucket bucket = local.get(key);
            if (bucket.expiresAt <= now) {
                bucket.count = 0;
                bucket.expiresAt = now + scenario.windowMs();
            }
            if (!mode.equals("record") && bucket.count >= scenario.limit()) {
                return Math.max(1, (bucket.expiresAt - now + 999) / 1000);
            }
        }
        if (!mode.equals("check")) {
            keys.forEach(key -> local.get(key).count++);
        }
        return 0;
    }

    private String key(RateLimitScenario scenario, String subject) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(subject.getBytes(StandardCharsets.UTF_8));
            return "classroom:rate:{realtime}:" + scenario.name() + ":" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    int localKeyCount() { return local.size(); }

    private static final class Bucket {
        private int count;
        private long expiresAt;
        private long time;
        private double tokens;

        private Bucket(long expiresAt, long time, double tokens) {
            this.expiresAt = expiresAt;
            this.time = time;
            this.tokens = tokens;
        }
    }
}
