package edu.classroom.observability;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** API-46 需要的只读数据：课堂已提交上界、在线观测名单、本课堂的待发布事件。 */
@Repository
public class ObservabilityRepository {
    private final JdbcTemplate jdbc;

    public ObservabilityRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 课堂写序号的已提交上界；视图已存在但尚无事件时按 0 返回。 */
    public String lastCommittedSeq(UUID roomId) {
        var values = jdbc.query("SELECT last_seq FROM classroom_writer WHERE room_id=?",
                (row, index) -> row.getString(1), roomId.toString());
        return values.stream().findFirst().orElse("0");
    }

    /** 只取现有有效成员；离开与被移出的学生不计入课堂在线人数。 */
    public List<String> joinedUserIds(UUID roomId) {
        return jdbc.query("SELECT user_id FROM membership WHERE room_id=? AND state='JOINED'",
                (row, index) -> row.getString(1), roomId.toString());
    }

    /**
     * 本课堂的待发布事件数与最老等待时长。等待时长在数据库内计算，
     * 避免应用实例与数据库时钟不一致带来的偏差。
     */
    public OutboxState outbox(UUID roomId) {
        return jdbc.queryForObject("""
            SELECT COUNT(*) AS pending,
                   COALESCE(MAX(TIMESTAMPDIFF(MICROSECOND, e.occurred_at, CURRENT_TIMESTAMP(3))), 0) AS oldest_us
            FROM outbox o JOIN room_event e ON e.event_id = o.event_id
            WHERE o.status IN ('PENDING', 'CLAIMED') AND e.room_id = ?
            """, (row, index) -> new OutboxState((int) row.getLong("pending"),
                Math.max(0, row.getLong("oldest_us") / 1000)), roomId.toString());
    }

    public record OutboxState(int pending, long oldestAgeMs) {
    }
}
