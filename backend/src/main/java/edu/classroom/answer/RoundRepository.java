package edu.classroom.answer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.question.RoundViews;
import edu.classroom.shared.api.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static edu.classroom.answer.RoundModels.*;

/**
 * question_round 与其冻结的题目版本。轮次引用不可变的 question_version，因此改题不会改变已发生的课堂。
 * 写路径调用方必须已经持有 classroom_writer 行锁。
 */
@Repository
public class RoundRepository {
    private static final TypeReference<List<RoundViews.Option>> OPTIONS = new TypeReference<>() {};
    private static final TypeReference<List<String>> IDS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final PageCursor cursors;
    private final ObjectMapper mapper;

    public RoundRepository(JdbcTemplate jdbc, PageCursor cursors, ObjectMapper mapper) {
        this.jdbc = jdbc; this.cursors = cursors; this.mapper = mapper;
    }

    /** 一次发布中冻结下来的全部事实：轮次状态 + 题目版本内容。 */
    public record Row(String roundId, String roomId, String questionId, int questionVersion, String state, int version,
                      int durationSeconds, boolean shuffleOptions, int eligibleCount, Instant openedAt, Instant deadlineAt,
                      Instant closedAt, Instant revealedAt, String sourceRoundId, String type, String stem,
                      List<RoundViews.Option> options, List<String> correctOptionIds, String explanation, String knowledgePointId) {

        public boolean revealed() { return "REVEALED".equals(state); }

        public RoundViews.Solution solution() { return new RoundViews.Solution(correctOptionIds, explanation); }

        /** 按冻结顺序生成当前用户视图；solutionVisible=false 时学生拿不到正确答案。 */
        public RoundViews.Round view(List<String> frozenOrder, boolean eligible, boolean solutionVisible) {
            List<RoundViews.Option> ordered = options;
            if (frozenOrder != null && !frozenOrder.isEmpty()) {
                var byId = new HashMap<String, RoundViews.Option>();
                options.forEach(option -> byId.put(option.optionId(), option));
                if (frozenOrder.size() != byId.size() || new HashSet<>(frozenOrder).size() != frozenOrder.size()
                        || !byId.keySet().containsAll(frozenOrder)) {
                    throw new IllegalStateException("Frozen option order does not match the question version");
                }
                ordered = frozenOrder.stream().map(byId::get).toList();
            }
            return new RoundViews.Round(roundId, roomId, questionId, questionVersion, state, version, type, stem, ordered,
                    knowledgePointId, durationSeconds, openedAt, deadlineAt, eligibleCount, eligible,
                    solutionVisible ? solution() : null, sourceRoundId);
        }
    }

    public Row find(UUID roomId, UUID roundId) {
        return maybeFind(roomId, roundId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    public Optional<Row> maybeFind(UUID roomId, UUID roundId) {
        return jdbc.query(base() + " WHERE r.room_id=? AND r.round_id=?", this::row, roomId.toString(), roundId.toString())
                .stream().findFirst();
    }

    /** 写路径使用：只锁轮次行，不锁题目版本，避免与题库编辑互相等待。 */
    public Row lock(UUID roomId, UUID roundId) {
        return jdbc.query(base() + " WHERE r.room_id=? AND r.round_id=? FOR UPDATE OF r", this::row,
                roomId.toString(), roundId.toString())
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    public Page<Row> list(UUID roomId, String cursor, int limit, boolean teacher) {
        String scope = "rounds:" + roomId + ":" + (teacher ? "ALL" : "VISIBLE");
        var position = cursors.decode(cursor, scope);
        var args = new ArrayList<Object>();
        StringBuilder sql = new StringBuilder(base() + " WHERE r.room_id=?");
        args.add(roomId.toString());
        if (!teacher) sql.append(" AND r.state<>'DRAFT'");
        if (position != null) {
            sql.append(" AND (r.created_at<? OR (r.created_at=? AND r.round_id<?))");
            args.add(Timestamp.from(position.at())); args.add(Timestamp.from(position.at())); args.add(position.id().toString());
        }
        sql.append(" ORDER BY r.created_at DESC,r.round_id DESC LIMIT ?");
        args.add(limit + 1);
        var rows = jdbc.query(sql.toString(), this::row, args.toArray());
        boolean more = rows.size() > limit;
        var items = rows.stream().limit(limit).toList();
        if (!more) return new Page<>(items, null);
        var last = items.get(items.size() - 1);
        return new Page<>(items, cursors.encode(scope, createdAt(last.roundId()), UUID.fromString(last.roundId())));
    }

    /** 轮次列表需要按创建时间翻页，这里补一次小查询取回该行的 created_at。 */
    private Instant createdAt(String roundId) {
        return jdbc.queryForObject("SELECT created_at FROM question_round WHERE round_id=?",
                (r, n) -> r.getTimestamp(1).toInstant(), roundId);
    }

    public void create(UUID roundId, UUID roomId, UUID questionId, int questionVersion, int durationSeconds,
                       boolean shuffleOptions, UUID sourceRoundId, Instant now) {
        jdbc.update("""
                INSERT INTO question_round(round_id,room_id,question_id,question_version,state,version,duration_seconds,
                    shuffle_options,source_round_id,eligible_count,created_at) VALUES(?,?,?,?,'DRAFT',1,?,?,?,0,?)
                """, roundId.toString(), roomId.toString(), questionId.toString(), questionVersion, durationSeconds,
                shuffleOptions, sourceRoundId == null ? null : sourceRoundId.toString(), Timestamp.from(now));
    }

    /** 开题时冻结的作答名单：此刻 JOINED 且未被移出的学生，离线学生同样在名单中。 */
    public List<String> eligibleStudentIds(UUID roomId) {
        return jdbc.query("SELECT user_id FROM membership WHERE room_id=? AND state='JOINED' ORDER BY joined_at,user_id",
                (r, n) -> r.getString(1), roomId.toString());
    }

    public void freeze(UUID roundId, String userId, List<String> optionOrder) {
        jdbc.update("INSERT INTO round_eligibility(round_id,user_id,option_order) VALUES(?,?,?)",
                roundId.toString(), userId, json(optionOrder));
    }

    public boolean eligible(UUID roundId, String userId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM round_eligibility WHERE round_id=? AND user_id=?",
                Integer.class, roundId.toString(), userId);
        return count != null && count > 0;
    }

    public List<String> optionOrder(UUID roundId, String userId) {
        return jdbc.query("SELECT option_order FROM round_eligibility WHERE round_id=? AND user_id=?",
                (r, n) -> json(r.getString(1), IDS), roundId.toString(), userId).stream().findFirst().orElse(null);
    }

    /** 列表投影一次取回本页所有轮次的冻结顺序，避免逐行查询。 */
    public Map<String, List<String>> optionOrders(UUID roomId, List<String> roundIds, String userId) {
        if (roundIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(roundIds.size(), "?"));
        var args = new ArrayList<Object>();
        args.add(userId);
        args.addAll(roundIds);
        var out = new HashMap<String, List<String>>();
        jdbc.query("SELECT round_id,option_order FROM round_eligibility WHERE user_id=? AND round_id IN (" + placeholders + ")",
                rs -> { out.put(rs.getString("round_id"), json(rs.getString("option_order"), IDS)); }, args.toArray());
        return out;
    }

    public boolean otherOpenRound(UUID roomId, UUID roundId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM question_round WHERE room_id=? AND state='OPEN' AND round_id<>?",
                Integer.class, roomId.toString(), roundId.toString());
        return count != null && count > 0;
    }

    public void open(UUID roundId, Instant now, Instant deadline, int eligibleCount) {
        int updated = jdbc.update("""
                UPDATE question_round SET state='OPEN',version=version+1,opened_at=?,deadline_at=?,eligible_count=?
                WHERE round_id=? AND state='DRAFT'
                """, Timestamp.from(now), Timestamp.from(deadline), eligibleCount, roundId.toString());
        if (updated == 0) throw new BusinessException(ErrorCode.ROUND_STATE_INVALID);
    }

    public void close(UUID roundId, Instant now) {
        jdbc.update("UPDATE question_round SET state='CLOSED',version=version+1,closed_at=? WHERE round_id=?",
                Timestamp.from(now), roundId.toString());
    }

    public void reveal(UUID roundId, Instant now) {
        jdbc.update("UPDATE question_round SET state='REVEALED',version=version+1,revealed_at=? WHERE round_id=?",
                Timestamp.from(now), roundId.toString());
    }

    /** 自动截止巡检：到期仍为 OPEN 的轮次。 */
    public List<String> dueRooms(int limit) {
        return jdbc.query("""
                SELECT DISTINCT room_id FROM question_round
                WHERE state='OPEN' AND deadline_at IS NOT NULL AND deadline_at<=CURRENT_TIMESTAMP(3)
                ORDER BY room_id LIMIT ?
                """, (r, n) -> r.getString(1), limit);
    }

    public List<Row> dueRounds(UUID roomId) {
        return jdbc.query(base() + " WHERE r.room_id=? AND r.state='OPEN' AND r.deadline_at<=CURRENT_TIMESTAMP(3) FOR UPDATE OF r",
                this::row, roomId.toString());
    }

    /** 统计推送只在最近一次已发布轮次上产生；没有已发布轮次时返回空。 */
    public Optional<Row> latestPublished(UUID roomId) {
        return jdbc.query(base() + " WHERE r.room_id=? AND r.state<>'DRAFT' ORDER BY r.created_at DESC,r.round_id DESC LIMIT 1",
                this::row, roomId.toString()).stream().findFirst();
    }

    public Instant now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", (r, n) -> r.getTimestamp(1).toInstant());
    }

    private String base() {
        return """
                SELECT r.*,v.question_type,v.stem,v.options_json,v.correct_option_ids,v.explanation,v.knowledge_point_id
                FROM question_round r JOIN question_version v ON v.question_id=r.question_id AND v.version=r.question_version
                """;
    }

    private Row row(ResultSet r, int index) throws SQLException {
        return new Row(r.getString("round_id"), r.getString("room_id"), r.getString("question_id"), r.getInt("question_version"),
                r.getString("state"), r.getInt("version"), r.getInt("duration_seconds"), r.getBoolean("shuffle_options"),
                r.getInt("eligible_count"), time(r, "opened_at"), time(r, "deadline_at"), time(r, "closed_at"),
                time(r, "revealed_at"), r.getString("source_round_id"), r.getString("question_type"), r.getString("stem"),
                json(r.getString("options_json"), OPTIONS), json(r.getString("correct_option_ids"), IDS),
                r.getString("explanation"), r.getString("knowledge_point_id"));
    }

    private Instant time(ResultSet row, String field) throws SQLException {
        var value = row.getTimestamp(field);
        return value == null ? null : value.toInstant();
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private <T> T json(String value, TypeReference<T> type) {
        try { return mapper.readValue(value, type); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("Invalid stored round JSON", e); }
    }
}
