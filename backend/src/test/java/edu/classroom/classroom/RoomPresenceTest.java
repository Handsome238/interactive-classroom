package edu.classroom.classroom;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RoomPresenceTest {
    @SuppressWarnings("unchecked")
    @Test void expiredFutureAndMalformedHeartbeatsAreNotOnline() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String,String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        Instant now = Instant.parse("2026-12-03T00:00:00Z"); long time = now.toEpochMilli();
        when(values.multiGet(anyCollection())).thenReturn(Arrays.asList(Long.toString(time - 14_999), Long.toString(time - 15_000), Long.toString(time + 1), "bad", null));
        var result = new RoomPresence(redis, mock(RoomAccess.class)).online(UUID.randomUUID(), List.of("a","b","c","d","e"), now);
        assertThat(result.get("a")).isTrue(); assertThat(result.get("b")).isFalse(); assertThat(result.get("c")).isFalse();
        assertThat(result).doesNotContainKeys("d","e");
    }

    @Test void redisOutageLeavesMembershipAuthorityInTheDatabase() {
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("offline"));
        assertThat(new RoomPresence(redis, mock(RoomAccess.class)).online(UUID.randomUUID(), List.of("student"), Instant.now())).isEmpty();
    }
}
