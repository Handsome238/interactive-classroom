package edu.classroom.realtime.application;

import edu.classroom.realtime.TestClock;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.classroom.RoomPresence;
import edu.classroom.identity.SessionUser;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PresenceServiceTest {
    @Test
    @SuppressWarnings("unchecked")
    void connectionZsetsAndARoomPresenceStringsUseSeparateKeys() {
        var clock = new TestClock();
        var template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> strings = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(strings);
        String room = UUID.randomUUID().toString();
        var user = new SessionUser(UUID.randomUUID().toString(), "学生", "STUDENT");
        var access = mock(RoomAccess.class);
        var roomPresence = new RoomPresence(template, access);
        var beans = new StaticListableBeanFactory();
        beans.addBean("roomPresence", roomPresence);
        doAnswer(invocation -> {
            List<String> keys = invocation.getArgument(1);
            assertThat(keys).containsExactly("classroom:realtime:connections:" + room + ":" + user.userId());
            RedisScript<List> script = invocation.getArgument(0);
            assertThat(script.getScriptAsString()).contains("ZADD", "ZREM");
            return List.of("0", "app-a:connection");
        }).when(template).execute(any(RedisScript.class), anyList(), any(Object[].class));
        var presence = new PresenceService(new RedisFallback(template, new RealtimeProperties(), clock), clock,
                beans.getBeanProvider(RoomPresence.class));
        assertThat(presence.heartbeat(room, user, "app-a", "connection").online()).isTrue();
        presence.instances(room, user.userId());
        presence.disconnect(room, user.userId(), "app-a", "connection");
        verify(strings).set(eq("classroom:presence:" + room + ":" + user.userId()), anyString(), eq(Duration.ofSeconds(15)));
        verify(access).requireMember(UUID.fromString(room), user, false);
        verify(template, times(3)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void aMissingRoomPresenceBeanPreservesLocalHeartbeatSupport() {
        var clock = new TestClock();
        var properties = new RealtimeProperties();
        properties.setRedisEnabled(false);
        var beans = new StaticListableBeanFactory();
        var presence = new PresenceService(new RedisFallback(mock(StringRedisTemplate.class), properties, clock), clock,
                beans.getBeanProvider(RoomPresence.class));
        assertThat(presence.heartbeat(UUID.randomUUID().toString(), new SessionUser("user", "学生", "STUDENT"),
                "app-a", "connection").online()).isTrue();
    }

    @Test
    void anOldConnectionCannotMarkANewerConnectionOfflineAndPresenceExpires() {
        var clock = new TestClock();
        var properties = new RealtimeProperties();
        properties.setRedisEnabled(false);
        var presence = new PresenceService(new RedisFallback(mock(StringRedisTemplate.class), properties, clock), clock);
        assertThat(presence.heartbeat("room", "user", "app-a", "old").becameOnline()).isTrue();
        assertThat(presence.heartbeat("room", "user", "app-a", "new").becameOnline()).isFalse();
        assertThat(presence.disconnect("room", "user", "app-a", "old").online()).isTrue();
        assertThat(presence.instances("room", "user")).containsExactly("app-a");
        clock.advance(Duration.ofSeconds(15));
        assertThat(presence.instances("room", "user")).isEmpty();
        assertThat(presence.heartbeat("room", "user", "app-b", "latest").becameOnline()).isTrue();
        assertThat(presence.disconnect("room", "user", "app-a", "new").online()).isTrue();
    }
}
