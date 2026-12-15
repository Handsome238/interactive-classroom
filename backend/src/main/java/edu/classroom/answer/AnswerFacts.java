package edu.classroom.answer;

import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 供 G 的知识点诊断（API-44）与二次测验比较（API-45）使用的只读事实入口。
 * 只暴露已提交的作答事实与冻结名单，不返回题目答案，也不做任何课堂状态写入。
 */
@Component
public class AnswerFacts {
    private static final int MAX_ROUNDS = 200;
    private final JdbcTemplate jdbc;

    public AnswerFacts(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** 一条已提交的作答事实；round_id + user_id 唯一。 */
    public record Fact(String roundId, String userId, boolean correct, Instant acceptedAt) {}

    public record Tally(long submitted, long correct) {}

    /** 指定轮次的作答事实；传入空集合时返回空列表。 */
    public List<Fact> facts(UUID roomId, Collection<UUID> roundIds) {
        if (roundIds == null || roundIds.isEmpty()) return List.of();
        var ids = roundIds.stream().limit(MAX_ROUNDS).map(UUID::toString).toList();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        var args = new ArrayList<Object>();
        args.add(roomId.toString());
        args.addAll(ids);
        return jdbc.query("SELECT round_id,user_id,is_correct,accepted_at FROM answer WHERE room_id=? AND round_id IN ("
                + placeholders + ") ORDER BY accepted_at,answer_id",
                (r, n) -> new Fact(r.getString("round_id"), r.getString("user_id"), r.getBoolean("is_correct"),
                        r.getTimestamp("accepted_at").toInstant()), args.toArray());
    }

    /** 只统计已公布轮次，供诊断使用。 */
    public List<String> revealedRoundIds(UUID roomId) {
        return jdbc.query("SELECT round_id FROM question_round WHERE room_id=? AND state='REVEALED' ORDER BY created_at,round_id",
                (r, n) -> r.getString(1), roomId.toString());
    }

    /** 开题时冻结的作答名单；未作答不算错，分母始终是该名单人数。 */
    public List<String> frozenStudentIds(UUID roundId) {
        return jdbc.query("SELECT user_id FROM round_eligibility WHERE round_id=? ORDER BY user_id",
                (r, n) -> r.getString(1), roundId.toString());
    }

    public Tally tally(UUID roundId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) AS submitted, COALESCE(SUM(CASE WHEN is_correct THEN 1 ELSE 0 END),0) AS correct
                FROM answer WHERE round_id=?
                """, (r, n) -> new Tally(r.getLong("submitted"), r.getLong("correct")), roundId.toString());
    }

    /** 轮次状态与冻结人数，供诊断判断"是否已公布""分母是多少"。 */
    public Optional<RoundFacts> round(UUID roomId, UUID roundId) {
        return jdbc.query("SELECT round_id,state,knowledge_point_id,eligible_count FROM question_round r JOIN question_version v "
                        + "ON v.question_id=r.question_id AND v.version=r.question_version WHERE r.room_id=? AND r.round_id=?",
                (r, n) -> new RoundFacts(r.getString("round_id"), r.getString("state"), r.getString("knowledge_point_id"),
                        r.getInt("eligible_count")), roomId.toString(), roundId.toString()).stream().findFirst();
    }

    public record RoundFacts(String roundId, String state, String knowledgePointId, int eligibleCount) {}
}
