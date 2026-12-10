package edu.classroom.replay;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 周期性补齐历史快照。每个课堂单独一个事务，一个课堂失败不影响其他课堂。
 * 两个实例同时扫描是安全的：同一 throughSeq 的写入由主键去重，内容由同一事件序列决定。
 */
@Component
@ConditionalOnProperty(prefix = "app.replay", name = "snapshot-enabled", havingValue = "true", matchIfMissing = true)
public class ReplaySnapshotScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(ReplaySnapshotScheduler.class);

    private final ReplaySnapshotStore snapshots;
    private final ReplaySnapshotService generator;
    private final ReplayProperties properties;

    public ReplaySnapshotScheduler(ReplaySnapshotStore snapshots, ReplaySnapshotService generator,
                                   ReplayProperties properties) {
        this.snapshots = snapshots;
        this.generator = generator;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${app.replay.snapshot-scan-ms:2000}", scheduler = "replayTaskScheduler")
    public void scanOnce() {
        for (var roomId : snapshots.pending(properties.getSnapshotIntervalEvents(), properties.getSnapshotBatch())) {
            try {
                generator.generate(roomId);
            } catch (RuntimeException e) {
                // 只记录资源标识；不打印事件载荷、题目内容或用户作答。
                LOG.warn("Historical snapshot generation failed: roomId={} type={}", roomId, e.getClass().getSimpleName());
            }
        }
    }
}
