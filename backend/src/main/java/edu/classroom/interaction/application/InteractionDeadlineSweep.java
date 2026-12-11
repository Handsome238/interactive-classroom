package edu.classroom.interaction.application;

import edu.classroom.interaction.persistence.InteractionRepository;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(prefix = "app.interaction", name = "deadline-sweep-enabled", havingValue = "true", matchIfMissing = true)
public class InteractionDeadlineSweep {
    private static final Logger LOG = LoggerFactory.getLogger(InteractionDeadlineSweep.class);
    private final InteractionRepository repository;
    private final CallTransitions transitions;

    public InteractionDeadlineSweep(InteractionRepository repository, CallTransitions transitions) {
        this.repository = repository;
        this.transitions = transitions;
    }

    @Scheduled(fixedDelayString = "${app.interaction.deadline-sweep-ms:500}")
    public void reconcileDueCalls() {
        for (UUID roomId : repository.dueRooms(100)) {
            try {
                transitions.expireRoom(roomId);
            } catch (RuntimeException error) {
                LOG.warn("Failed to reconcile interaction deadline for room {}", roomId, error);
            }
        }
    }
}
