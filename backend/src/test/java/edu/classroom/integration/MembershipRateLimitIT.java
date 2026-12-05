package edu.classroom.integration;

import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 通过 HTTP 入口验证 A 接入 C 的限流；真实 MySQL，测试配置使用 C 的本地降级计数。 */
class MembershipRateLimitIT extends ClassroomIntegrationSupport {
    @MockitoBean Clock clock;
    private final AtomicLong now = new AtomicLong();

    @BeforeEach void fixedTime() {
        now.set(Instant.parse("2026-12-05T08:00:00Z").toEpochMilli());
        when(clock.millis()).thenAnswer(invocation -> now.get());
        when(clock.instant()).thenAnswer(invocation -> Instant.ofEpochMilli(now.get()));
    }

    @Test void quotaIsPerAccountAndExpiryAllowsTheOriginalIdempotentRetry() throws Exception {
        var room = createRoom(2);
        String roomId = room.path("roomId").asText();
        var input = Map.of("joinCode", room.path("joinCode").asText());
        UUID firstKey = UUID.randomUUID();
        var first = data(write(POST, "/memberships", student, input, firstKey).andExpect(status().isOk()));
        for (int n = 1; n < 10; n++) {
            write(POST, "/memberships", student, input, UUID.randomUUID()).andExpect(status().isOk());
        }
        // 限流只拒绝本次请求，不移出已加入的成员，也不新增业务或幂等记录。
        write(POST, "/memberships", student, input, firstKey).andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("RATE_LIMITED")).andExpect(header().string("Retry-After", "60"));
        assertThat(seq(roomId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT state FROM membership WHERE room_id=? AND user_id=?", String.class,
            roomId, student.userId())).isEqualTo("JOINED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_record WHERE user_id=? AND resource_path='/api/v1/memberships'",
            Integer.class, student.userId())).isEqualTo(10);
        write(POST, "/memberships", otherStudent, input, UUID.randomUUID()).andExpect(status().isOk());
        now.addAndGet(30_000);
        write(POST, "/memberships", student, input, firstKey).andExpect(status().isTooManyRequests())
            .andExpect(header().string("Retry-After", "30"));
        now.addAndGet(30_000);
        var replay = data(write(POST, "/memberships", student, input, firstKey).andExpect(status().isOk())
            .andExpect(header().string("X-Idempotent-Replay", "true")));
        assertThat(replay).isEqualTo(first);
        assertThat(seq(roomId)).isEqualTo(2);
    }

    @Test void failedJoinCodesConsumeQuotaWithoutChangingExistingMembership() throws Exception {
        String roomId = createRoom(1).path("roomId").asText();
        member(roomId, student, "JOINED");
        int candidate = 100000;
        while (jdbc.queryForObject("SELECT COUNT(*) FROM classroom WHERE join_code=?", Integer.class,
                Integer.toString(candidate)) != 0) candidate++;
        var input = Map.of("joinCode", Integer.toString(candidate));
        for (int n = 0; n < 10; n++) {
            write(POST, "/memberships", student, input, UUID.randomUUID()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ROOM_NOT_FOUND"));
        }
        write(POST, "/memberships", student, input, UUID.randomUUID()).andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("RATE_LIMITED")).andExpect(header().string("Retry-After", "60"));
        assertThat(jdbc.queryForObject("SELECT state FROM membership WHERE room_id=? AND user_id=?", String.class,
            roomId, student.userId())).isEqualTo("JOINED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_record WHERE user_id=?", Integer.class, student.userId())).isZero();
        assertThat(seq(roomId)).isZero();
    }

    @Test void concurrentHttpRequestsCannotExceedTheAccountQuota() throws Exception {
        var room = createRoom(1);
        String roomId = room.path("roomId").asText();
        var input = Map.of("joinCode", room.path("joinCode").asText());
        var pool = Executors.newFixedThreadPool(8);
        try {
            var actions = new ArrayList<Callable<Integer>>();
            for (int n = 0; n < 24; n++) actions.add(() -> {
                var result = write(POST, "/memberships", student, input, UUID.randomUUID()).andReturn().getResponse();
                if (result.getStatus() == 429) {
                    assertThat(mapper.readTree(result.getContentAsByteArray()).path("code").asText()).isEqualTo("RATE_LIMITED");
                    assertThat(result.getHeader("Retry-After")).isEqualTo("60");
                }
                return result.getStatus();
            });
            var results = new ArrayList<Integer>();
            for (var result : pool.invokeAll(actions)) results.add(result.get(10, TimeUnit.SECONDS));
            assertThat(Collections.frequency(results, 200)).isEqualTo(10);
            assertThat(Collections.frequency(results, 429)).isEqualTo(14);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM membership WHERE room_id=? AND state='JOINED'", Integer.class, roomId)).isEqualTo(1);
            assertThat(seq(roomId)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }
}
