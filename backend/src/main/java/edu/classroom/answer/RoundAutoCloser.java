package edu.classroom.answer;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 自动截止巡检。两个实例可以同时触发，但转换由 classroom_writer 行锁串行化，
 * 锁内重查后只有第一次把 OPEN 改成 CLOSED（与人工 close 同一状态判断）。
 */
@Component
@ConditionalOnProperty(name = "app.rounds.auto-close-enabled", havingValue = "true", matchIfMissing = true)
public class RoundAutoCloser {
    private static final Logger log = LoggerFactory.getLogger(RoundAutoCloser.class);
    private final RoundRepository rounds;
    private final RoundService service;
    private final int batchSize;

    public RoundAutoCloser(RoundRepository rounds, RoundService service,
                           @Value("${app.rounds.auto-close-batch:50}") int batchSize) {
        this.rounds = rounds; this.service = service; this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${app.rounds.auto-close-ms:1000}")
    public void closeDue() {
        List<String> rooms;
        try {
            rooms = rounds.dueRooms(batchSize);
        } catch (RuntimeException e) {
            log.warn("round auto-close scan failed: {}", e.getMessage());
            return;
        }
        for (String roomId : rooms) {
            try {
                int closed = service.autoClose(java.util.UUID.fromString(roomId));
                if (closed > 0) log.info("auto-closed {} round(s) in room {}", closed, roomId);
            } catch (RuntimeException e) {
                // 单个课堂失败不影响其他课堂；下一轮巡检会重试。
                log.warn("round auto-close failed for room {}: {}", roomId, e.getMessage());
            }
        }
    }
}
