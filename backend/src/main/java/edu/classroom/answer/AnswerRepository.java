package edu.classroom.answer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.shared.api.PageCursor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static edu.classroom.answer.AnswerModels.*;

/** answer 表：(room_id,round_id,user_id) 唯一，是"首次正式答案生效"的最后一道边界。 */
@Repository
public class AnswerRepository {
    private static final TypeReference<List<String>> IDS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final PageCursor cursors;
    private final ObjectMapper mapper;

    public AnswerRepository(JdbcTemplate jdbc, PageCursor cursors, ObjectMapper mapper) {
        this.jdbc = jdbc; this.cursors = cursors; this.mapper = mapper;
    }

    public record Stored(String answerId, String roomId, String roundId, String userId, List<String> selected,
                         boolean correct, Instant acceptedAt, long roomSeq) {}

    public Stored find(UUID roomId, UUID roundId, String userId) {
        return jdbc.query("SELECT * FROM answer WHERE room_id=? AND round_id=? AND user_id=?",
                this::stored, roomId.toString(), roundId.toString(), userId).stream().findFirst().orElse(null);
    }

    public List<Stored> ofRound(UUID roomId, UUID roundId) {
        return jdbc.query("SELECT * FROM answer WHERE room_id=? AND round_id=? ORDER BY accepted_at,answer_id",
                this::stored, roomId.toString(), roundId.toString());
    }

    /**
     * 在已持有课堂写锁的事务里读取当前事件序号并加一。
     * 随后的 EventAppender.append 会复用同一序号（锁内没有其他写入者），答案的 room_seq 与事件序号因此严格一致。
     */
    public long nextRoomSeq(UUID roomId) {
        Long last = jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=? FOR UPDATE",
                Long.class, roomId.toString());
        if (last == null) throw new IllegalStateException("classroom_writer row is missing");
        return last + 1;
    }

    public void insert(Stored answer) {
        jdbc.update("""
                INSERT INTO answer(answer_id,room_id,round_id,user_id,selected_option_ids,is_correct,accepted_at,room_seq)
                VALUES(?,?,?,?,?,?,?,?)
                """, answer.answerId(), answer.roomId(), answer.roundId(), answer.userId(), json(answer.selected()),
                answer.correct(), Timestamp.from(answer.acceptedAt()), answer.roomSeq());
    }

    /** 教师查看的作答明细，按 acceptedAt、answerId 稳定分页。 */
    public Page<AnswerRecord> page(UUID roomId, UUID roundId, String cursor, int limit) {
        String scope = "answers:" + roundId;
        var position = cursors.decode(cursor, scope);
        var args = new ArrayList<Object>();
        StringBuilder sql = new StringBuilder("""
                SELECT a.*,u.display_name FROM answer a JOIN app_user u ON u.user_id=a.user_id
                WHERE a.room_id=? AND a.round_id=?
                """);
        args.add(roomId.toString()); args.add(roundId.toString());
        if (position != null) {
            sql.append(" AND (a.accepted_at>? OR (a.accepted_at=? AND a.answer_id>?))");
            args.add(Timestamp.from(position.at())); args.add(Timestamp.from(position.at())); args.add(position.id().toString());
        }
        sql.append(" ORDER BY a.accepted_at,a.answer_id LIMIT ?");
        args.add(limit + 1);
        var rows = jdbc.query(sql.toString(), (r, n) -> new AnswerRecord(UUID.fromString(r.getString("user_id")),
                r.getString("display_name"), view(stored(r, n), r.getBoolean("is_correct"))), args.toArray());
        boolean more = rows.size() > limit;
        var items = rows.stream().limit(limit).toList();
        if (!more) return new Page<>(items, null);
        var last = items.get(items.size() - 1).answer();
        return new Page<>(items, cursors.encode(scope, last.acceptedAt(), last.answerId()));
    }

    public static Answer view(Stored stored, Boolean isCorrect) {
        return new Answer(UUID.fromString(stored.answerId()), UUID.fromString(stored.roundId()), stored.selected(),
                stored.acceptedAt(), Long.toString(stored.roomSeq()), isCorrect);
    }

    private Stored stored(ResultSet row, int index) throws SQLException {
        return new Stored(row.getString("answer_id"), row.getString("room_id"), row.getString("round_id"),
                row.getString("user_id"), json(row.getString("selected_option_ids"), IDS), row.getBoolean("is_correct"),
                row.getTimestamp("accepted_at").toInstant(), row.getLong("room_seq"));
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private <T> T json(String value, TypeReference<T> type) {
        try { return mapper.readValue(value, type); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("Invalid stored answer JSON", e); }
    }
}

