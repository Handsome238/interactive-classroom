package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.classroom.answer.RoundStatisticsProviderAdapter;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * C 的 100ms 合并窗口调用这个 SPI 生成教师端 stats.updated。
 * 这里验证它返回的结构、覆盖序号与"没有已发布轮次时为空"的语义（WebSocket 传输由 C 的用例覆盖）。
 */
class StatisticsPushIT extends RoundsTestSupport {
    @Autowired RoundStatisticsProviderAdapter adapter;

    @Test
    void pushPayloadCoversTheAnswerSequenceAndHidesItselfWhenNothingIsPublished() throws Exception {
        String[] ctx = openedSingleChoiceRound(List.of(student), 60);
        String roomId = ctx[0], roundId = ctx[1];
        var answer = submit(roomId, roundId, student, List.of("opt_a"), UUID.randomUUID());

        var pushed = adapter.statistics(UUID.fromString(roomId), teacher, answer.get("roomSeq").asText()).orElseThrow();
        assertThat(pushed.get("roundId").asText()).isEqualTo(roundId);
        assertThat(pushed.get("eligibleCount").asInt()).isEqualTo(1);
        assertThat(pushed.get("submittedCount").asInt()).isEqualTo(1);
        assertThat(pushed.get("correctCount").asInt()).isEqualTo(1);
        assertThat(pushed.get("optionCounts")).hasSize(2);
        assertThat(new java.math.BigInteger(pushed.get("throughSeq").asText()))
                .isGreaterThanOrEqualTo(new java.math.BigInteger(answer.get("roomSeq").asText()));
        assertThat(pushed.get("generatedAt").asText()).isNotBlank();

        // 没有已发布轮次的课堂没有可推送的统计
        String emptyRoom = startedRoom(5);
        assertThat(adapter.statistics(UUID.fromString(emptyRoom), teacher, "1")).isEmpty();
        // 非本课堂教师（学生身份）不产生推送
        assertThat(adapter.statistics(UUID.fromString(roomId), student, answer.get("roomSeq").asText())).isEmpty();
    }

    @Test
    void reversePublicationFollowsOpenSequenceInsteadOfDraftCreationTime() throws Exception {
        String room = startedRoom(5);
        member(room, student, "JOINED");
        String question = question(teacher, "SINGLE", List.of("a", "b"), List.of("a")).path("questionId").asText();
        String first = draftRound(room, question, 60, true).path("roundId").asText();
        String second = draftRound(room, question, 60, true).path("roundId").asText();
        openRound(room, second);
        write(HttpMethod.POST, "/rooms/" + room + "/rounds/" + second + "/close", teacher,
                Map.of("expectedVersion", 2), UUID.randomUUID()).andExpect(status().isOk());
        openRound(room, first);
        String seq = submit(room, first, student, List.of("a"), UUID.randomUUID()).path("roomSeq").asText();
        var pushed = adapter.statistics(UUID.fromString(room), teacher, seq).orElseThrow();
        var snapshot = data(write(HttpMethod.GET, "/rooms/" + room + "/snapshot", teacher, null, null));
        assertThat(pushed.path("roundId").asText()).isEqualTo(first);
        assertThat(pushed.path("submittedCount").asInt()).isOne();
        assertThat(pushed.path("throughSeq").asLong()).isGreaterThanOrEqualTo(Long.parseLong(seq));
        assertThat(snapshot.at("/statistics/roundId")).isEqualTo(pushed.path("roundId"));
        assertThat(snapshot.at("/statistics/submittedCount")).isEqualTo(pushed.path("submittedCount"));
    }

    @Test
    void pushIsProducedForTheLatestPublishedRoundOnly() throws Exception {
        String roomId = startedRoom(5);
        member(roomId, student, "JOINED");
        var question = question(teacher, "SINGLE", List.of("opt_a", "opt_b"), List.of("opt_a"));
        String first = draftRound(roomId, question.get("questionId").asText(), 60, true).get("roundId").asText();
        openRound(roomId, first);
        submit(roomId, first, student, List.of("opt_a"), UUID.randomUUID());

        // 备题（DRAFT）不是"已发布"，推送仍指向最近一次发布过的轮次
        draftRound(roomId, question.get("questionId").asText(), 60, true);
        var pushed = adapter.statistics(UUID.fromString(roomId), teacher, "1").orElseThrow();
        assertThat(pushed.get("roundId").asText()).isEqualTo(first);
        assertThat(pushed.get("submittedCount").asInt()).isEqualTo(1);
    }
}
