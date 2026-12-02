package edu.classroom.classroom;

import edu.classroom.identity.SessionUser;
import java.time.*;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** C 在已认证的 WebSocket 心跳中调用 heartbeat；在线观测不改变数据库成员资格。 */
@Component
public class RoomPresence {
    private final StringRedisTemplate redis;
    private final RoomAccess access;
    public RoomPresence(StringRedisTemplate redis, RoomAccess access) { this.redis = redis; this.access = access; }

    public void heartbeat(UUID roomId, SessionUser user) {
        access.requireMember(roomId, user, false);
        try { redis.opsForValue().set(key(roomId, user.userId()), Long.toString(Instant.now().toEpochMilli()), Duration.ofSeconds(15)); }
        catch (DataAccessException unavailable) { /* 在线观测允许随 Redis 故障丢失，授权仍来自 MySQL。 */ }
    }

    public Map<String, Boolean> online(UUID roomId, List<String> userIds, Instant observedAt) {
        if (userIds.isEmpty()) return Map.of();
        try {
            var values = redis.opsForValue().multiGet(userIds.stream().map(id -> key(roomId, id)).toList());
            if (values == null) return Map.of();
            var result = new HashMap<String, Boolean>();
            for (int i = 0; i < userIds.size(); i++) {
                String value = values.get(i);
                if (value == null) continue;
                try {
                    long age = observedAt.toEpochMilli() - Long.parseLong(value);
                    result.put(userIds.get(i), age >= 0 && age < 15_000);
                } catch (NumberFormatException ignored) { /* 无效临时值按离线处理。 */ }
            }
            return result;
        } catch (DataAccessException unavailable) { return Map.of(); }
    }

    private String key(UUID roomId, String userId) { return "classroom:presence:" + roomId + ":" + userId; }
}
