package edu.classroom.realtime.application;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.realtime")
public class RealtimeProperties {
    private boolean outboxEnabled = true;
    private boolean rabbitListenerEnabled = true;
    private boolean reconcilerEnabled = true;
    private boolean heartbeatCheckEnabled = true;
    private boolean redisEnabled = true;
    @Min(1)
    private int outboxBatchSize = 100;
    @Min(1)
    private int outboxLeaseSeconds = 15;
    @Min(1)
    private long outboxPollMs = 50;
    @Min(1)
    private long reconcileMs = 2000;

    public boolean isOutboxEnabled() { return outboxEnabled; }
    public boolean isHeartbeatCheckEnabled() { return heartbeatCheckEnabled; }
    public void setHeartbeatCheckEnabled(boolean value) { heartbeatCheckEnabled = value; }
    public boolean isRedisEnabled() { return redisEnabled; }
    public void setRedisEnabled(boolean value) { redisEnabled = value; }
    public void setOutboxEnabled(boolean value) { outboxEnabled = value; }
    public boolean isRabbitListenerEnabled() { return rabbitListenerEnabled; }
    public void setRabbitListenerEnabled(boolean value) { rabbitListenerEnabled = value; }
    public boolean isReconcilerEnabled() { return reconcilerEnabled; }
    public void setReconcilerEnabled(boolean value) { reconcilerEnabled = value; }
    public int getOutboxBatchSize() { return outboxBatchSize; }
    public void setOutboxBatchSize(int value) { outboxBatchSize = value; }
    public int getOutboxLeaseSeconds() { return outboxLeaseSeconds; }
    public void setOutboxLeaseSeconds(int value) { outboxLeaseSeconds = value; }
    public long getOutboxPollMs() { return outboxPollMs; }
    public void setOutboxPollMs(long value) { outboxPollMs = value; }
    public long getReconcileMs() { return reconcileMs; }
    public void setReconcileMs(long value) { reconcileMs = value; }
}
