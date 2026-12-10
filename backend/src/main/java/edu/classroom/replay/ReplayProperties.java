package edu.classroom.replay;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.replay")
public class ReplayProperties {
    private boolean snapshotEnabled = true;
    /** 距上一快照累计多少个持久化事件后生成新快照；契约的对外值固定为 200。 */
    @Min(1)
    private int snapshotIntervalEvents = 200;
    @Min(1)
    private int snapshotBatch = 50;
    @Min(100)
    private long snapshotScanMs = 2000;

    public boolean isSnapshotEnabled() { return snapshotEnabled; }
    public void setSnapshotEnabled(boolean value) { snapshotEnabled = value; }
    public int getSnapshotIntervalEvents() { return snapshotIntervalEvents; }
    public void setSnapshotIntervalEvents(int value) { snapshotIntervalEvents = value; }
    public int getSnapshotBatch() { return snapshotBatch; }
    public void setSnapshotBatch(int value) { snapshotBatch = value; }
    public long getSnapshotScanMs() { return snapshotScanMs; }
    public void setSnapshotScanMs(long value) { snapshotScanMs = value; }
}
