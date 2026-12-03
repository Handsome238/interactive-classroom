package edu.classroom.realtime.application;

import edu.classroom.realtime.persistence.RoomSequenceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "app.realtime", name = "reconciler-enabled", havingValue = "true", matchIfMissing = true)
public class MissingEventReconciler {
    private static final Logger LOG = LoggerFactory.getLogger(MissingEventReconciler.class);
    private final RoomWakeupDispatcher dispatcher;
    private final RoomSequenceRepository sequences;

    public MissingEventReconciler(RoomWakeupDispatcher dispatcher, RoomSequenceRepository sequences) {
        this.dispatcher = dispatcher;
        this.sequences = sequences;
    }

    @Scheduled(fixedRateString = "${app.realtime.reconcile-ms:2000}", scheduler = "realtimeTaskScheduler")
    public void reconcileOnce() {
        var active = dispatcher.activeRooms();
        if (active.isEmpty()) {
            return;
        }
        sequences.findLastSequences(active.keySet()).forEach((roomId, lastSeq) -> {
            if (Long.parseLong(lastSeq) > Long.parseLong(active.get(roomId))) {
                try {
                    dispatcher.wakeup(roomId, lastSeq);
                } catch (RuntimeException e) {
                    LOG.warn("Room reconciliation callback failed: code=WAKEUP_FAILED");
                }
            }
        });
    }
}
