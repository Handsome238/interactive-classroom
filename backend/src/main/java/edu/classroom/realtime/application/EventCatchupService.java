package edu.classroom.realtime.application;

import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.domain.EventCatchupQuery;
import edu.classroom.realtime.domain.EventPage;
import edu.classroom.realtime.domain.EventProjectionContext;
import edu.classroom.realtime.domain.EventView;
import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import edu.classroom.shared.event.EventType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EventCatchupService {
    private final RoomAccess access;
    private final RoomEventRepository repository;
    private final EventVisibilityProjector projector;
    private final Counter replayCounter;
    private final Counter websocketCounter;

    public EventCatchupService(RoomAccess access, RoomEventRepository repository,
                               EventVisibilityProjector projector, MeterRegistry registry) {
        this.access = access;
        this.repository = repository;
        this.projector = projector;
        replayCounter = registry.counter("classroom_event_replay_total", "reason", "http_catchup");
        websocketCounter = registry.counter("classroom_event_replay_total", "reason", "ws_catchup");
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EventPage catchup(UUID roomId, SessionUser user, EventCatchupQuery query) {
        access.requireMember(roomId, user, true);
        var page = readPage(roomId, user, query);
        replayCounter.increment();
        return page;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EventPage catchupForSubscription(UUID roomId, SessionUser user, EventCatchupQuery query) {
        access.requireMember(roomId, user, false);
        var page = readPage(roomId, user, query);
        websocketCounter.increment();
        return page;
    }

    private EventPage readPage(UUID roomId, SessionUser user, EventCatchupQuery query) {
        var head = repository.head(roomId);
        BigInteger currentUpper = BigInteger.valueOf(head.lastSeq());
        if (query.afterSeq().compareTo(currentUpper) > 0) {
            throw new BusinessException(ErrorCode.CURSOR_AHEAD);
        }
        BigInteger upper = query.untilSeq() == null ? currentUpper : query.untilSeq().min(currentUpper);
        if (query.afterSeq().compareTo(upper) > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
        if (head.lastSeq() > 0) {
            Long earliest = repository.earliestAvailable(roomId);
            BigInteger earliestAvailable = earliest == null ? currentUpper.add(BigInteger.ONE) : BigInteger.valueOf(earliest);
            if (query.afterSeq().compareTo(earliestAvailable.subtract(BigInteger.ONE)) < 0) {
                throw new BusinessException(ErrorCode.CURSOR_EXPIRED);
            }
        }
        long after = query.afterSeq().longValueExact();
        long headSeq = upper.longValueExact();
        var raw = repository.scan(roomId, after, headSeq, query.limit());
        var context = EventProjectionContext.EMPTY;
        if (!user.userId().equals(head.ownerId()) && !raw.isEmpty()) {
            var openedRounds = raw.stream().filter(event -> event.type() == EventType.ROUND_OPENED)
                    .map(event -> event.payload().at("/round/roundId").asText()).collect(Collectors.toSet());
            boolean hasAnswers = raw.stream().anyMatch(event -> event.type() == EventType.ANSWER_ACCEPTED);
            boolean hasCallText = raw.stream().anyMatch(event -> event.type() == EventType.CALL_TEXT);
            context = new EventProjectionContext(hasAnswers ? repository.revealedAtSequences(roomId, headSeq) : Map.of(),
                    repository.optionOrders(openedRounds, user.userId()),
                    hasCallText ? repository.callParticipants(roomId, headSeq) : Map.of());
        }
        var events = new ArrayList<EventView>();
        for (var event : raw) {
            projector.project(event, user, head.ownerId(), context).ifPresent(events::add);
        }
        long scannedThrough = raw.isEmpty() ? after : raw.get(raw.size() - 1).roomSeq();
        return new EventPage(events, Long.toString(scannedThrough), Long.toString(headSeq), scannedThrough < headSeq);
    }
}
