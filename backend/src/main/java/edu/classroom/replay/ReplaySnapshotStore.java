package edu.classroom.replay;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** room_snapshot 的读取与写入；行内容只追加，不复用旧序号。 */
@Repository
public class ReplaySnapshotStore {
    public record Base(long seq, String stateJson, Instant generatedAt) {}

    private final JdbcTemplate jdbc;

    public ReplaySnapshotStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** 不晚于 atSeq 的最近快照；序号 0 的初始快照由课堂创建事务保存。 */
    public Optional<Base> nearest(UUID roomId, long atSeq) {
        return jdbc.query("""
            SELECT through_seq, state_json, generated_at FROM room_snapshot
            WHERE room_id=? AND through_seq<=? ORDER BY through_seq DESC LIMIT 1
            """, (row, index) -> new Base(row.getLong("through_seq"), row.getString("state_json"),
                row.getTimestamp("generated_at").toInstant()), roomId.toString(), atSeq).stream().findFirst();
    }

    public Long maxThroughSeq(UUID roomId) {
        return jdbc.queryForObject("SELECT MAX(through_seq) FROM room_snapshot WHERE room_id=?", Long.class, roomId.toString());
    }

    public long head(UUID roomId) {
        Long head = jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=?", Long.class, roomId.toString());
        return head == null ? 0 : head;
    }

    /** 两个实例可能同时生成同一序号；先提交的一行保留，后来者只能写入内容相同的行。 */
    public void insert(UUID roomId, long throughSeq, String stateJson, Instant generatedAt) {
        jdbc.update("""
            INSERT INTO room_snapshot(room_id,through_seq,state_json,generated_at,schema_version) VALUES(?,?,?,?,1)
            ON DUPLICATE KEY UPDATE through_seq=VALUES(through_seq)
            """, roomId.toString(), throughSeq, stateJson, java.sql.Timestamp.from(generatedAt));
    }

    /**
     * 需要补快照的课堂：距上一快照已累计 intervalEvents 个事件，或期间发生过关键状态切换
     * （截止、公布、结课）。积压最多的课堂先处理。
     */
    public List<UUID> pending(int intervalEvents, int limit) {
        return jdbc.query("""
            SELECT w.room_id FROM classroom_writer w
            LEFT JOIN (SELECT room_id,MAX(through_seq) AS snap FROM room_snapshot GROUP BY room_id) s ON s.room_id=w.room_id
            WHERE w.last_seq > COALESCE(s.snap,0)
              AND (w.last_seq - COALESCE(s.snap,0) >= ?
                   OR EXISTS (SELECT 1 FROM room_event e WHERE e.room_id=w.room_id AND e.room_seq > COALESCE(s.snap,0)
                              AND e.event_type IN ('ROUND_CLOSED','ROUND_REVEALED','ROOM_ENDED')))
            ORDER BY w.last_seq - COALESCE(s.snap,0) DESC, w.room_id
            LIMIT ?
            """, (row, index) -> UUID.fromString(row.getString(1)), intervalEvents, limit);
    }
}
