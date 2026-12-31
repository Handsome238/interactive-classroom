package edu.classroom.replay;

import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** API-42/43：打开回放并定位到不晚于 atSeq 的最近快照。 */
@Service
public class ReplayService {
    /** 契约固定为每 200 个持久化事件生成候选快照。 */
    public static final int SNAPSHOT_INTERVAL_EVENTS = 200;

    private final RoomAccess access;
    private final RoomEventRepository events;
    private final ReplaySnapshotStore snapshots;
    private final RoomStateCodec codec;
    private final RoomStateProjector projector;
    private final JdbcTemplate jdbc;

    public ReplayService(RoomAccess access, RoomEventRepository events, ReplaySnapshotStore snapshots,
                         RoomStateCodec codec, RoomStateProjector projector, JdbcTemplate jdbc) {
        this.access = access;
        this.events = events;
        this.snapshots = snapshots;
        this.codec = codec;
        this.projector = projector;
        this.jdbc = jdbc;
    }

    /** 进行中的课堂也可复盘；上界在打开时固定，之后公布的内容需要重新打开。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReplayModels.Manifest manifest(UUID roomId, SessionUser user) {
        access.requireMember(roomId, user, true);
        var head = events.head(roomId);
        long first = Optional.ofNullable(events.earliestAvailable(roomId)).orElse(head.lastSeq());
        var span = jdbc.queryForObject("SELECT MIN(occurred_at) AS f,MAX(occurred_at) AS l FROM room_event WHERE room_id=?",
            (row, index) -> {
                var from = row.getTimestamp("f");
                var to = row.getTimestamp("l");
                return new Instant[]{from == null ? null : from.toInstant(), to == null ? null : to.toInstant()};
            }, roomId.toString());
        long duration = span == null || span[0] == null ? 0 : Math.max(0, Duration.between(span[0], span[1]).toMillis());
        return new ReplayModels.Manifest(roomId, Long.toString(first), Long.toString(head.lastSeq()),
            (int) Math.min(Integer.MAX_VALUE, duration), SNAPSHOT_INTERVAL_EVENTS, false);
    }

    /**
     * 返回不晚于 atSeq 的最近快照。快照之后的事件由客户端用 GET /events 分页补齐，
     * 因此这里不把状态提前推进到 atSeq，避免同一份快照因请求序号不同而产生不同内容。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReplayModels.Snapshot locate(UUID roomId, SessionUser user, String atSeq) {
        access.requireMember(roomId, user, true);
        long requested = sequence(atSeq);
        var head = events.head(roomId);
        if (requested > head.lastSeq()) throw new BusinessException(ErrorCode.CURSOR_AHEAD);
        long oldest = events.oldestCursor(roomId, head.lastSeq());
        if (requested < oldest) throw new BusinessException(ErrorCode.CURSOR_EXPIRED);
        // 即使目标还在窗口内，也不能返回一份已无法补齐的旧快照。
        var base = snapshots.nearest(roomId, requested).filter(snapshot -> snapshot.seq() >= oldest)
                .orElseThrow(() -> new BusinessException(ErrorCode.CURSOR_EXPIRED));
        var state = codec.read(base.stateJson());
        state.throughSeq = base.seq();
        var snapshot = projector.project(state, user, head.ownerId(), base.generatedAt());
        return new ReplayModels.Snapshot(Long.toString(requested), Long.toString(base.seq()), snapshot);
    }

    static long sequence(String value) {
        if (value == null || !value.matches("(0|[1-9][0-9]*)")) throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
    }
}
