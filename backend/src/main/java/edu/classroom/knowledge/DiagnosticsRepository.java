package edu.classroom.knowledge;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 诊断与二次测验只读查询；所有方法在调用方的一致性读事务内执行。 */
@Repository
public class DiagnosticsRepository {
    public record Aggregate(UUID knowledgePointId, String name, int rounds, int responses, int corrects, int participants) {}

    private final JdbcTemplate jdbc;

    public DiagnosticsRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public long head(UUID roomId) {
        Long head = jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=?", Long.class, roomId.toString());
        return head == null ? 0 : head;
    }

    public Instant now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", (row, index) -> row.getTimestamp(1).toInstant());
    }

    /** 只统计本课堂已经公布的轮次；没有公开过的知识点不会出现在结果里。 */
    public List<Aggregate> aggregates(UUID roomId) {
        return jdbc.query("""
            SELECT v.knowledge_point_id AS kp, k.name,
                   COUNT(DISTINCT r.round_id) AS rounds,
                   COUNT(a.answer_id) AS responses,
                   COALESCE(SUM(CASE WHEN a.is_correct THEN 1 ELSE 0 END),0) AS corrects,
                   COUNT(DISTINCT a.user_id) AS participants
            FROM question_round r
            JOIN question_version v ON v.question_id=r.question_id AND v.version=r.question_version
            JOIN knowledge_point k ON k.knowledge_point_id=v.knowledge_point_id
            LEFT JOIN answer a ON a.round_id=r.round_id
            WHERE r.room_id=? AND r.state='REVEALED'
            GROUP BY v.knowledge_point_id,k.name
            ORDER BY k.name,v.knowledge_point_id
            """, (row, index) -> new Aggregate(UUID.fromString(row.getString("kp")), row.getString("name"),
                row.getInt("rounds"), row.getInt("responses"), row.getInt("corrects"), row.getInt("participants")),
            roomId.toString());
    }

    /** 同知识点、本课堂未使用、未归档；按创建时间与题目 ID 稳定排序。 */
    public List<UUID> recommendedQuestions(String ownerId, UUID knowledgePointId, UUID roomId, int limit) {
        return jdbc.query("""
            SELECT q.question_id FROM question q
            JOIN question_version v ON v.question_id=q.question_id AND v.version=q.latest_version
            WHERE q.owner_id=? AND v.knowledge_point_id=? AND q.archived=FALSE
              AND NOT EXISTS (SELECT 1 FROM question_round r WHERE r.room_id=? AND r.question_id=q.question_id)
            ORDER BY q.created_at,q.question_id LIMIT ?
            """, (row, index) -> UUID.fromString(row.getString(1)), ownerId, knowledgePointId.toString(), roomId.toString(), limit);
    }

    public record RoundRef(UUID roundId, UUID questionId, int questionVersion, String state, String sourceRoundId) {}

    public RoundRef round(UUID roomId, UUID roundId) {
        return jdbc.query("""
            SELECT round_id,question_id,question_version,state,source_round_id FROM question_round
            WHERE room_id=? AND round_id=?
            """, (row, index) -> new RoundRef(UUID.fromString(row.getString("round_id")), UUID.fromString(row.getString("question_id")),
                row.getInt("question_version"), row.getString("state"), row.getString("source_round_id")),
            roomId.toString(), roundId.toString()).stream().findFirst().orElse(null);
    }

    public UUID knowledgePointOf(UUID questionId, int version) {
        return jdbc.query("SELECT knowledge_point_id FROM question_version WHERE question_id=? AND version=?",
            (row, index) -> UUID.fromString(row.getString(1)), questionId.toString(), version)
            .stream().findFirst().orElse(null);
    }

    /** 两轮共同作答的去重学生；返回值按 (第一次是否正确, 第二次是否正确) 归入四个计数。 */
    public record PairCounts(int matched, int beforeCorrect, int afterCorrect) {}

    public PairCounts pairs(UUID roundId, UUID sourceRoundId) {
        return jdbc.queryForObject("""
            SELECT COUNT(*) AS matched,
                   COALESCE(SUM(CASE WHEN s.is_correct THEN 1 ELSE 0 END),0) AS before_correct,
                   COALESCE(SUM(CASE WHEN r.is_correct THEN 1 ELSE 0 END),0) AS after_correct
            FROM answer s JOIN answer r ON r.user_id=s.user_id AND r.round_id=?
            WHERE s.round_id=?
            """, (row, index) -> new PairCounts(row.getInt("matched"), row.getInt("before_correct"), row.getInt("after_correct")),
            roundId.toString(), sourceRoundId.toString());
    }
}
