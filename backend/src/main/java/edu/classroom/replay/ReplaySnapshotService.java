package edu.classroom.replay;

import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 历史完整快照的生成。事务使用 REPEATABLE READ：上界 last_seq 与事件行来自同一一致性视图，
 * 因此快照的 throughSeq 与内容严格对应（T09 快照竞态）。
 */
@Service
public class ReplaySnapshotService {
    private final ReplaySnapshotStore snapshots;
    private final RoomStateService states;
    private final RoomStateCodec codec;
    private final JdbcTemplate jdbc;

    public ReplaySnapshotService(ReplaySnapshotStore snapshots, RoomStateService states, RoomStateCodec codec,
                                 JdbcTemplate jdbc) {
        this.snapshots = snapshots;
        this.states = states;
        this.codec = codec;
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public boolean generate(UUID roomId) {
        long head = snapshots.head(roomId);
        if (head == 0) return false;
        Long existing = snapshots.maxThroughSeq(roomId);
        if (existing != null && existing >= head) return false;
        var state = states.stateAt(roomId, head);
        Instant generatedAt = now();
        state.generatedAt = generatedAt;
        snapshots.insert(roomId, head, codec.write(state), generatedAt);
        return true;
    }

    private Instant now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", (row, index) -> row.getTimestamp(1).toInstant());
    }
}
