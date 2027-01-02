package edu.classroom.realtime.application;

import edu.classroom.realtime.TestClock;
import edu.classroom.realtime.domain.RateLimitScenario;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RateLimitServiceTest {
    private final TestClock clock = new TestClock();
    private final StringRedisTemplate template = mock(StringRedisTemplate.class);

    private RateLimitService service(boolean enabled) {
        var properties = new RealtimeProperties();
        properties.setRedisEnabled(enabled);
        return new RateLimitService(new RedisFallback(template, properties, clock), clock);
    }

    @Test
    void batchAndSingleAnswersShareQuotasWithoutBlockingOtherStudents() {
        var limits = service(false);
        for (int i = 0; i < 5; i++) limits.acquire(RateLimitScenario.ANSWER_SUBMIT, "full");
        var group = java.util.List.of("full", "free");
        assertThat(limits.acquireAnswers(group)).containsOnlyKeys("full");
        for (int i = 0; i < 4; i++) limits.acquire(RateLimitScenario.ANSWER_SUBMIT, "free");
        assertThatThrownBy(() -> limits.acquire(RateLimitScenario.ANSWER_SUBMIT, "free"))
                .isInstanceOf(RateLimitedException.class);
        clock.advance(Duration.ofSeconds(1));
        assertThat(limits.acquireAnswers(group)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = RateLimitScenario.class, names = "RTC_SIGNALING", mode = EnumSource.Mode.EXCLUDE)
    void normalFixedWindowRejectsExcessAndExpires(RateLimitScenario scenario) {
        var service = service(false);
        for (int i = 0; i < scenario.limit(); i++) { service.acquire(scenario, "subject"); }
        assertThatThrownBy(() -> service.acquire(scenario, "subject")).isInstanceOfSatisfying(RateLimitedException.class,
                error -> assertThat(error.retryAfterSeconds()).isEqualTo(scenario.windowMs() / 1000));
        clock.advance(Duration.ofMillis(scenario.windowMs()));
        assertThatCode(() -> service.acquire(scenario, "subject")).doesNotThrowAnyException();
        verifyNoInteractions(template);
    }

    @Test
    void rtcHasBurstOneHundredAndRefillsFiftyTokensPerSecond() {
        var service = service(false);
        for (int i = 0; i < 100; i++) { service.acquire(RateLimitScenario.RTC_SIGNALING, "session"); }
        assertThatThrownBy(() -> service.acquire(RateLimitScenario.RTC_SIGNALING, "session")).isInstanceOf(RateLimitedException.class);
        clock.advance(Duration.ofMillis(20));
        service.acquire(RateLimitScenario.RTC_SIGNALING, "session");
        assertThatThrownBy(() -> service.acquire(RateLimitScenario.RTC_SIGNALING, "session")).isInstanceOf(RateLimitedException.class);
    }

    @Test
    void loginChecksDoNotConsumeFailuresAndAccountOrSourceCanLimitIndependently() {
        var service = service(false);
        for (int i = 0; i < 50; i++) { service.checkLogin("teacher", "source"); }
        for (int i = 0; i < 10; i++) {
            service.checkLogin("teacher", "source");
            service.recordLoginFailure("teacher", "source");
        }
        assertThatThrownBy(() -> service.checkLogin("TEACHER", "another-source")).isInstanceOf(RateLimitedException.class);
        assertThatThrownBy(() -> service.checkLogin("another-user", "source")).isInstanceOf(RateLimitedException.class);
        service.checkLogin("another-user", "another-source");
        clock.advance(Duration.ofSeconds(60));
        service.checkLogin("teacher", "source");
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisResultIsAuthoritativeAndUsesAnAtomicTtlScript() {
        var calls = new AtomicInteger();
        doAnswer(invocation -> {
            RedisScript<Long> script = invocation.getArgument(0);
            assertThat(script.getScriptAsString()).contains("INCR", "PEXPIRE", "PTTL");
            return calls.incrementAndGet() <= 2 ? 0L : 7L;
        }).when(template).execute(any(RedisScript.class), anyList(), any(Object[].class));
        var service = service(true);
        service.acquire(RateLimitScenario.JOIN_ROOM, "user");
        service.acquire(RateLimitScenario.JOIN_ROOM, "user");
        assertThatThrownBy(() -> service.acquire(RateLimitScenario.JOIN_ROOM, "user"))
                .isInstanceOfSatisfying(RateLimitedException.class, error -> assertThat(error.retryAfterSeconds()).isEqualTo(7));
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisExceptionFallsBackToBoundedLocalLimitsAndOpensACircuit() {
        doThrow(new RedisConnectionFailureException("test unavailable")).when(template)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));
        var service = service(true);
        for (int i = 0; i < 5; i++) { service.acquire(RateLimitScenario.ANSWER_SUBMIT, "student"); }
        assertThatThrownBy(() -> service.acquire(RateLimitScenario.ANSWER_SUBMIT, "student")).isInstanceOf(RateLimitedException.class);
        verify(template, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        clock.advance(Duration.ofSeconds(5));
        service.acquire(RateLimitScenario.ANSWER_SUBMIT, "student");
        verify(template, times(2)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void localKeyCardinalityIsBounded() {
        var service = service(false);
        for (int i = 0; i < 10_010; i++) { service.acquire(RateLimitScenario.JOIN_ROOM, "user-" + i); }
        assertThat(service.localKeyCount()).isEqualTo(10_000);
    }
}
