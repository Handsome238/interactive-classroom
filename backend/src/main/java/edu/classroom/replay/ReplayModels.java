package edu.classroom.replay;

import edu.classroom.classroom.RoomSnapshotService;
import java.util.UUID;

/** API-42/43 的响应模型。 */
public final class ReplayModels {
    private ReplayModels() {}

    public record Manifest(UUID roomId, String firstSeq, String headSeq, int durationMs, int snapshotIntervalEvents,
                           boolean mediaIncluded) {}

    /** requestedSeq 是客户端要定位的序号；snapshotSeq 是实际返回的快照序号，之后由 events 补齐。 */
    public record Snapshot(String requestedSeq, String snapshotSeq, RoomSnapshotService.Snapshot snapshot) {}
}
