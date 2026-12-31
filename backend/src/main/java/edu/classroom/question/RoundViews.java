package edu.classroom.question;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 当前快照用的 B 模块读取入口。调用方提供同一事务读取的已提交上界，不读临时统计缓存。 */
@Component
public class RoundViews {
    public record Option(String optionId, String text) {}
    public record Solution(List<String> correctOptionIds, String explanation) {}
    public record Round(String roundId, String roomId, String questionId, int questionVersion, String state, int version,
                        String type, String stem, List<Option> options, String knowledgePointId, int durationSeconds,
                        Instant openedAt, Instant deadlineAt, int eligibleCount, boolean eligible, Solution solution, String sourceRoundId) {}
    public record Answer(String answerId, String roundId, List<String> selectedOptionIds, Instant acceptedAt, String roomSeq, Boolean isCorrect) {}
    public record OptionCount(String optionId, int count) {}
    public record Statistics(String roundId, int eligibleCount, int submittedCount, int correctCount, int unansweredCount,
                             Double participationRate, Double correctRate, List<OptionCount> optionCounts, String throughSeq, Instant generatedAt, String freshness) {}
    public record Projection(Round activeRound, Answer myAnswer, Statistics statistics) {}
    private static final TypeReference<List<Option>> OPTIONS = new TypeReference<>() {};
    private static final TypeReference<List<String>> IDS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    public RoundViews(JdbcTemplate jdbc, ObjectMapper mapper) { this.jdbc = jdbc; this.mapper = mapper; }

    public Optional<String> latestPublishedId(UUID roomId, long throughSeq) {
        // 数据库时间可能相同或回拨；使用发布事件的提交序号确定最新轮次。
        var opened = jdbc.query("""
            SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.round.roundId')) FROM room_event
            WHERE room_id=? AND event_type='ROUND_OPENED' AND room_seq<=?
            ORDER BY room_seq DESC LIMIT 1
            """, (r,n) -> r.getString(1), roomId.toString(), throughSeq).stream().findFirst();
        if (opened.isPresent()) return opened;
        // 开题事件已进入历史快照时，快照仍保留最后发布的轮次。序号 0 和未开题快照均无此值。
        return jdbc.query("""
            SELECT JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.activeRoundId')) FROM room_snapshot
            WHERE room_id=? AND through_seq>0 AND through_seq<=?
            ORDER BY through_seq DESC LIMIT 1
            """, (r,n) -> r.getString(1), roomId.toString(), throughSeq).stream()
                .filter(id -> id != null && !"null".equals(id)).findFirst();
    }

    public Projection latestPublished(UUID roomId, String userId, boolean teacher, String throughSeq, Instant generatedAt) {
        var published = latestPublishedId(roomId, Long.parseLong(throughSeq));
        if (published.isEmpty()) return new Projection(null, null, null);
        var rows = jdbc.query("""
            SELECT r.*,v.question_type,v.stem,v.options_json,v.correct_option_ids,v.explanation,v.knowledge_point_id
            FROM question_round r JOIN question_version v ON v.question_id=r.question_id AND v.version=r.question_version
            WHERE r.room_id=? AND r.round_id=? AND r.state<>'DRAFT'
            """, this::round, roomId.toString(), published.get());
        if (rows.isEmpty()) throw new IllegalStateException("Published event has no matching round and question version");
        var original = rows.get(0);
        var order = teacher ? List.<String>of() : jdbc.query("SELECT option_order FROM round_eligibility WHERE round_id=? AND user_id=?",
            (r,n) -> r.getString(1), original.roundId(), userId);
        List<Option> options = original.options();
        if (!order.isEmpty()) {
            var ids = json(order.get(0), IDS);
            var byId = new HashMap<String, Option>(); original.options().forEach(option -> byId.put(option.optionId(), option));
            if (ids.size() != byId.size() || new HashSet<>(ids).size() != ids.size() || !byId.keySet().containsAll(ids))
                throw new IllegalStateException("Frozen option order does not match question version");
            options = ids.stream().map(byId::get).toList();
        }
        boolean solutionVisible = teacher || original.state().equals("REVEALED");
        var visible = new Round(original.roundId(), original.roomId(), original.questionId(), original.questionVersion(), original.state(), original.version(),
            original.type(), original.stem(), options, original.knowledgePointId(), original.durationSeconds(), original.openedAt(), original.deadlineAt(),
            original.eligibleCount(), !teacher && !order.isEmpty(), solutionVisible ? original.solution() : null, original.sourceRoundId());
        String sql = "SELECT * FROM answer WHERE round_id=?";
        Object[] args = teacher ? new Object[]{original.roundId()} : new Object[]{original.roundId(), userId};
        if (!teacher) sql += " AND user_id=?";
        var answers = jdbc.query(sql, (r,n) -> new Answer(r.getString("answer_id"), r.getString("round_id"), json(r.getString("selected_option_ids"), IDS),
            r.getTimestamp("accepted_at").toInstant(), r.getString("room_seq"), solutionVisible ? r.getBoolean("is_correct") : null), args);
        if (!teacher) return new Projection(visible, answers.stream().findFirst().orElse(null), null);
        int submitted = answers.size(), correct = (int)answers.stream().filter(answer -> Boolean.TRUE.equals(answer.isCorrect())).count();
        var counts = new LinkedHashMap<String, Integer>(); original.options().forEach(option -> counts.put(option.optionId(), 0));
        answers.forEach(answer -> answer.selectedOptionIds().forEach(id -> counts.compute(id, (key,value) -> {
            if (value == null) throw new IllegalStateException("Answer option outside frozen question version");
            return value + 1;
        })));
        var statistics = new Statistics(original.roundId(), original.eligibleCount(), submitted, correct, original.eligibleCount() - submitted,
            original.eligibleCount() == 0 ? null : (double)submitted / original.eligibleCount(), submitted == 0 ? null : (double)correct / submitted,
            counts.entrySet().stream().map(entry -> new OptionCount(entry.getKey(), entry.getValue())).toList(), throughSeq, generatedAt, "LIVE");
        return new Projection(visible, null, statistics);
    }

    private Round round(ResultSet row, int index) throws SQLException {
        return new Round(row.getString("round_id"), row.getString("room_id"), row.getString("question_id"), row.getInt("question_version"), row.getString("state"), row.getInt("version"),
            row.getString("question_type"), row.getString("stem"), json(row.getString("options_json"), OPTIONS), row.getString("knowledge_point_id"), row.getInt("duration_seconds"),
            time(row, "opened_at"), time(row, "deadline_at"), row.getInt("eligible_count"), false,
            new Solution(json(row.getString("correct_option_ids"), IDS), row.getString("explanation")), row.getString("source_round_id"));
    }
    private Instant time(ResultSet row, String field) throws SQLException { var time = row.getTimestamp(field); return time == null ? null : time.toInstant(); }
    private <T> T json(String value, TypeReference<T> type) {
        try { return mapper.readValue(value, type); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("Invalid stored question JSON", e); }
    }
}
