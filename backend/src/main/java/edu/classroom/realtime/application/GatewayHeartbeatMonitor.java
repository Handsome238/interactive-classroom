package edu.classroom.realtime.application;

import edu.classroom.realtime.api.RoomWebSocketHandler;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "app.realtime", name = "heartbeat-check-enabled", havingValue = "true", matchIfMissing = true)
public class GatewayHeartbeatMonitor {
    private final RoomWebSocketHandler handler;

    public GatewayHeartbeatMonitor(RoomWebSocketHandler handler) { this.handler = handler; }

    @Scheduled(fixedDelay = 1000, scheduler = "gatewayTaskScheduler")
    public void checkConnections() { handler.checkConnections(); }
}
