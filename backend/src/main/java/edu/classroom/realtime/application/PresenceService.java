package edu.classroom.realtime.application;

import edu.classroom.classroom.RoomPresence;
import edu.classroom.identity.SessionUser;
import java.time.Clock;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class PresenceService {
    private static final DefaultRedisScript<List> SCRIPT = new DefaultRedisScript<>("""
        redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[2])
        local before = redis.call('ZCARD', KEYS[1])
        if ARGV[1] == 'touch' then redis.call('ZADD', KEYS[1], ARGV[3], ARGV[4]) end
        if ARGV[1] == 'remove' then redis.call('ZREM', KEYS[1], ARGV[4]) end
        redis.call('PEXPIRE', KEYS[1], 20000)
        local values = redis.call('ZRANGE', KEYS[1], 0, -1)
        table.insert(values, 1, tostring(before))
        return values
        """, List.class);
    private final RedisFallback redis;
    private final Clock clock;
    private final RoomPresence roomPresence;
    private final ConcurrentHashMap<String, Entry> local = new ConcurrentHashMap<>();

    public PresenceService(RedisFallback redis, Clock clock) {
        this(redis, clock, null);
    }

    @Autowired
    public PresenceService(RedisFallback redis, Clock clock, ObjectProvider<RoomPresence> roomPresence) {
        this.redis = redis;
        this.clock = clock;
        this.roomPresence = roomPresence == null ? null : roomPresence.getIfAvailable();
    }

    public Snapshot touch(String room, String user, String instance, String connection) {
        return update("touch", room, user, instance + ":" + connection);
    }

    public Snapshot heartbeat(String room, String user, String instance, String connection) {
        return touch(room, user, instance, connection);
    }

    public Snapshot heartbeat(String room, SessionUser user, String instance, String connection) {
        if (roomPresence != null) {
            roomPresence.heartbeat(UUID.fromString(room), user);
        }
        return heartbeat(room, user.userId(), instance, connection);
    }

    public Snapshot remove(String room, String user, String instance, String connection) {
        return update("remove", room, user, instance + ":" + connection);
    }

    public Snapshot disconnect(String room, String user, String instance, String connection) {
        return remove(room, user, instance, connection);
    }

    public Set<String> instances(String room, String user) { return update("read", room, user, "").instances(); }

    private Snapshot update(String action, String room, String user, String token) {
        Snapshot fallback = local(action, room, user, token);
        long now = clock.millis();
        var result = redis.execute(template -> template.execute(SCRIPT, List.of("classroom:realtime:connections:" + room + ":" + user),
                action, Long.toString(now), Long.toString(now + 15_000), token));
        if (!result.available() || result.value() == null) {
            return fallback;
        }
        var values = result.value();
        var instances = new HashSet<String>();
        for (int i = 1; i < values.size(); i++) {
            instances.add(values.get(i).toString().split(":", 2)[0]);
        }
        return new Snapshot(Set.copyOf(instances), Integer.parseInt(values.get(0).toString()) == 0 && !instances.isEmpty());
    }

    private synchronized Snapshot local(String action, String room, String user, String token) {
        long now = clock.millis();
        local.entrySet().removeIf(entry -> entry.getValue().until <= now);
        boolean before = local.values().stream().anyMatch(entry -> entry.room.equals(room) && entry.user.equals(user));
        String key = room + ":" + user + ":" + token;
        if (action.equals("touch")) {
            if (local.size() >= 10_000 && !local.containsKey(key)) {
                local.entrySet().stream().min(Comparator.comparingLong(entry -> entry.getValue().until))
                        .ifPresent(entry -> local.remove(entry.getKey(), entry.getValue()));
            }
            local.put(key, new Entry(room, user, token.split(":", 2)[0], now + 15_000));
        } else if (action.equals("remove")) {
            local.remove(key);
        }
        var instances = new HashSet<String>();
        local.values().stream().filter(entry -> entry.room.equals(room) && entry.user.equals(user))
                .forEach(entry -> instances.add(entry.instance));
        return new Snapshot(Set.copyOf(instances), !before && !instances.isEmpty());
    }

    public record Snapshot(Set<String> instances, boolean becameOnline) {
        public boolean online() { return !instances.isEmpty(); }
    }

    private record Entry(String room, String user, String instance, long until) {
    }
}
