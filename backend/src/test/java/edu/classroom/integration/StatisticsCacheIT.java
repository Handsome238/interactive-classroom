package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.classroom.answer.StatisticsStore;
import edu.classroom.question.RoundViews;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;

/**
 * 统计缓存的覆盖判定（T05/T07 的判定逻辑）：缓存覆盖当前上界时返回 CACHED，
 * 有新作答时回库重算并返回 LIVE；缓存清空后仍能从数据库得出同一份计数。
 * 真实 Redis 的读写由 H 的双实例环境验证，这里用同接口的内存实现验证判定逻辑。
 */
@TestPropertySource(properties = "app.rounds.statistics-cache-enabled=true")
@Import(StatisticsCacheIT.CacheConfiguration.class)
class StatisticsCacheIT extends RoundsTestSupport {
    @Autowired InMemoryStatisticsStore store;

    @TestConfiguration
    static class CacheConfiguration {
        @Bean @Primary InMemoryStatisticsStore inMemoryStatisticsStore() { return new InMemoryStatisticsStore(); }
    }

    static class InMemoryStatisticsStore implements StatisticsStore {
        private final Map<UUID, RoundViews.Statistics> values = new ConcurrentHashMap<>();
        @Override public Optional<RoundViews.Statistics> find(UUID roundId) { return Optional.ofNullable(values.get(roundId)); }
        @Override public void save(RoundViews.Statistics statistics) {
            values.put(UUID.fromString(statistics.roundId()), statistics);
        }
        void clear() { values.clear(); }
    }

    @Test
    void cacheIsReusedOnlyWhileItCoversTheCurrentUpperBound() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student, otherStudent), 60);
        String roomId = ctx[0], roundId = ctx[1];
        submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());

        var first = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/statistics", teacher, null, null)
                .andExpect(status().isOk()));
        assertThat(first.get("freshness").asText()).isEqualTo("LIVE");
        assertThat(first.get("submittedCount").asInt()).isEqualTo(1);

        // 没有新事件：缓存覆盖上界，返回 CACHED
        var cached = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/statistics", teacher, null, null)
                .andExpect(status().isOk()));
        assertThat(cached.get("freshness").asText()).isEqualTo("CACHED");
        assertThat(cached.get("throughSeq").asText()).isEqualTo(first.get("throughSeq").asText());

        // 新作答产生新事件序号，缓存不再覆盖，必须回库重算
        submit(roomId, roundId, otherStudent, List.of("opt_b"), UUID.randomUUID());
        var refreshed = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/statistics", teacher, null, null)
                .andExpect(status().isOk()));
        assertThat(refreshed.get("freshness").asText()).isEqualTo("LIVE");
        assertThat(refreshed.get("submittedCount").asInt()).isEqualTo(2);
        assertThat(refreshed.get("correctCount").asInt()).isEqualTo(1);

        // 清空缓存（等价于 Redis 被清空）后可重建出同一份计数
        store.clear();
        var rebuilt = data(write(HttpMethod.GET, "/rooms/" + roomId + "/rounds/" + roundId + "/statistics", teacher, null, null)
                .andExpect(status().isOk()));
        assertThat(rebuilt.get("submittedCount").asInt()).isEqualTo(2);
        assertThat(rebuilt.get("correctCount").asInt()).isEqualTo(1);
        assertThat(rebuilt.get("freshness").asText()).isEqualTo("LIVE");
    }

    @Test
    void ignoresCacheFromADifferentRoundOrSnapshotAndRepairsInvalidSequences() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        var id = UUID.fromString(ctx[1]);
        String path = "/rooms/" + ctx[0] + "/rounds/" + id + "/statistics";
        write(HttpMethod.GET, path, teacher, null, null).andExpect(status().isOk());
        var original = store.find(id).orElseThrow();
        String upper = original.throughSeq();
        for (String seq : List.of(upper, Long.toString(Long.parseLong(upper) + 1), "invalid")) {
            String round = seq.equals(upper) ? UUID.randomUUID().toString() : id.toString();
            store.values.put(id, new RoundViews.Statistics(round, 1, 1, 1, 0, 1.0, 1.0,
                    original.optionCounts(), seq, original.generatedAt(), "LIVE"));
            var result = data(write(HttpMethod.GET, path, teacher, null, null).andExpect(status().isOk()));
            assertThat(result.get("freshness").asText()).isEqualTo("LIVE");
            assertThat(result.get("submittedCount").asInt()).isZero();
            assertThat(store.find(id).orElseThrow().throughSeq()).isEqualTo(upper);
            assertThat(store.find(id).orElseThrow().roundId()).isEqualTo(id.toString());
        }
    }
}
