package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import edu.classroom.answer.RedisStatisticsStore;
import edu.classroom.realtime.application.RateLimitService;
import edu.classroom.realtime.application.RealtimeProperties;
import edu.classroom.realtime.application.RedisFallback;
import edu.classroom.realtime.domain.RateLimitScenario;
import java.time.Clock;
import edu.classroom.question.RoundViews;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 真实 Redis 验证统计缓存：键名、TTL、完整替换与 Redis 不可用时的降级。
 * 需要可用的 Redis 时通过环境变量启用（CI/Compose 环境）：
 * CLASSROOM_TEST_REDIS_HOST / CLASSROOM_TEST_REDIS_PORT / CLASSROOM_TEST_REDIS_PASSWORD。
 */
@EnabledIfEnvironmentVariable(named = "CLASSROOM_TEST_REDIS_HOST", matches = ".+")
class RedisStatisticsStoreIT {
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate template;
    private static ObjectMapper mapper;

    @BeforeAll
    static void connect() {
        String host = System.getenv("CLASSROOM_TEST_REDIS_HOST");
        int port = Integer.parseInt(System.getenv().getOrDefault("CLASSROOM_TEST_REDIS_PORT", "6379"));
        String password = System.getenv().getOrDefault("CLASSROOM_TEST_REDIS_PASSWORD", "");
        var configuration = new RedisStandaloneConfiguration(host, port);
        if (!password.isBlank()) configuration.setPassword(password);
        factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        mapper = new ObjectMapper().registerModule(new ParameterNamesModule()).registerModule(new JavaTimeModule());
    }

    @AfterAll
    static void disconnect() {
        if (factory != null) factory.destroy();
    }

    private static RoundViews.Statistics sample(String roundId, int submitted) {
        return new RoundViews.Statistics(roundId, 3, submitted, 1, 3 - submitted,
                (double) submitted / 3, (double) 1 / submitted,
                List.of(new RoundViews.OptionCount("opt_a", submitted), new RoundViews.OptionCount("opt_b", 0)),
                "42", Instant.parse("2026-12-11T10:00:00Z"), "LIVE");
    }

    @Test
    void sharedRedisCountsSingleAndGroupedAnswersAcrossNodes() {
        var props = new RealtimeProperties();
        props.setRedisEnabled(true);
        var clock = Clock.systemUTC();
        var first = new RateLimitService(new RedisFallback(template, props, clock), clock);
        var second = new RateLimitService(new RedisFallback(template, props, clock), clock);
        String user = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        first.acquire(RateLimitScenario.ANSWER_SUBMIT, user);
        for (int i = 1; i < 5; i++) assertThat(first.acquireAnswers(List.of(user))).isEmpty();
        assertThat(second.acquireAnswers(List.of(other, user))).containsOnlyKeys(user);
    }

    @Test
    void roundTripsStatisticsUnderTheDocumentedKeyWithTtl() {
        var store = new RedisStatisticsStore(template, mapper, 5_000);
        String roundId = UUID.randomUUID().toString();
        store.save(sample(roundId, 2));

        var found = store.find(UUID.fromString(roundId)).orElseThrow();
        assertThat(found.roundId()).isEqualTo(roundId);
        assertThat(found.eligibleCount()).isEqualTo(3);
        assertThat(found.submittedCount()).isEqualTo(2);
        assertThat(found.correctCount()).isEqualTo(1);
        assertThat(found.unansweredCount()).isEqualTo(1);
        assertThat(found.correctRate()).isEqualTo(0.5);
        assertThat(found.throughSeq()).isEqualTo("42");
        assertThat(found.generatedAt()).isEqualTo(Instant.parse("2026-12-11T10:00:00Z"));
        assertThat(found.optionCounts()).hasSize(2);

        Long ttl = template.getExpire(RedisStatisticsStore.PREFIX + roundId);
        assertThat(ttl).isNotNull().isPositive().isLessThanOrEqualTo(5);
    }

    @Test
    void savingAgainReplacesTheWholeSnapshotInsteadOfAccumulating() {
        var store = new RedisStatisticsStore(template, mapper, 5_000);
        String roundId = UUID.randomUUID().toString();
        store.save(sample(roundId, 1));
        store.save(sample(roundId, 3));

        var found = store.find(UUID.fromString(roundId)).orElseThrow();
        assertThat(found.submittedCount()).isEqualTo(3);
        assertThat(found.unansweredCount()).isZero();
        assertThat(found.optionCounts().get(0).count()).isEqualTo(3);
    }

    @Test
    void unavailableRedisDegradesToCacheMissWithoutThrowing() {
        // 指向一个没有服务在听的端口：读写都必须退化为"未命中/跳过"，不能把异常抛给答题链路。
        var client = org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(300)).build();
        var broken = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 16380), client);
        broken.afterPropertiesSet();
        try {
            var store = new RedisStatisticsStore(new StringRedisTemplate(broken), mapper, 1_000);
            assertThat(store.find(UUID.randomUUID())).isEmpty();
            store.save(sample(UUID.randomUUID().toString(), 1)); // 不得抛异常
        } finally {
            broken.destroy();
        }
    }

    @Test
    void unknownRoundIsACacheMiss() {
        var store = new RedisStatisticsStore(template, mapper, 1_000);
        assertThat(store.find(UUID.randomUUID())).isEmpty();
    }

    @Test
    void prefixIsStableSoOtherModulesCanInspectTheKey() {
        assertThat(RedisStatisticsStore.PREFIX).isEqualTo("classroom:stats:");
        assertThat(Duration.ofSeconds(5)).isPositive();
    }
}

