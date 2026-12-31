package edu.classroom.replay;

import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 从最近的持久快照开始，按 roomSeq 顺序应用事件，得到目标序号的状态。
 * 调用方必须已经校验目标序号不超过已提交上界。
 */
@Service
public class RoomStateService {
    private static final int PAGE = 500;

    private final ReplaySnapshotStore snapshots;
    private final RoomEventRepository events;
    private final RoomStateApplier applier;
    private final RoomStateCodec codec;

    public RoomStateService(ReplaySnapshotStore snapshots, RoomEventRepository events, RoomStateApplier applier,
                            RoomStateCodec codec) {
        this.snapshots = snapshots;
        this.events = events;
        this.applier = applier;
        this.codec = codec;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RoomState stateAt(UUID roomId, long atSeq) {
        var base = snapshots.nearest(roomId, atSeq)
            .orElseThrow(() -> new BusinessException(ErrorCode.CURSOR_EXPIRED));
        return rebuild(base, roomId, atSeq);
    }

    /** 只从序号 0 重建，用于一致性校验；正常运行走 stateAt。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RoomState replayFromInitial(UUID roomId, long atSeq) {
        var base = snapshots.nearest(roomId, 0)
            .orElseThrow(() -> new BusinessException(ErrorCode.CURSOR_EXPIRED));
        return rebuild(base, roomId, atSeq);
    }

    private RoomState rebuild(ReplaySnapshotStore.Base base, UUID roomId, long atSeq) {
        var state = codec.read(base.stateJson());
        state.throughSeq = base.seq();
        long cursor = base.seq();
        while (cursor < atSeq) {
            var page = events.scan(roomId, cursor, atSeq, PAGE);
            if (page.isEmpty()) {
                throw new IllegalStateException("Event log ends at " + cursor + " before requested " + atSeq);
            }
            for (var event : page) {
                if (event.roomSeq() != cursor + 1) throw new BusinessException(ErrorCode.CURSOR_EXPIRED);
                applier.apply(state, event);
                cursor = event.roomSeq();
            }
        }
        if (cursor != atSeq) throw new IllegalStateException("Rebuild stopped at " + cursor + " instead of " + atSeq);
        state.throughSeq = atSeq;
        return state;
    }
}
