package edu.classroom.realtime.application;

import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.domain.EventCatchupQuery;
import edu.classroom.realtime.domain.EventPage;
import edu.classroom.realtime.domain.EventProjectionContext;
import edu.classroom.realtime.domain.EventView;
import edu.classroom.realtime.domain.RoomEvent;
import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import edu.classroom.shared.event.EventType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EventCatchupService {
    private static final int MAX_CACHED_ROOMS = 32;
    private static final int MAX_TAIL_EVENTS = 512;
    private static final int MAX_REVEAL_ENTRIES = 64;
    private final RoomAccess access;
    private final RoomEventRepository repository;
    private final EventVisibilityProjector projector;
    private final Counter replayCounter;
    private final Counter websocketCounter;
    private record RevealKey(UUID room, long headSeq) {}
    // 原始 room_event 一经提交只追加不修改；按课堂缓存近期连续尾部事件，供同课堂多连接共享原始读取。
    // 缓存绝不包含个人投影；成员权限、游标过期、公布状态和字段裁剪仍按每个连接独立核对。
    private final Map<UUID, LinkedHashMap<Long, RoomEvent>> roomTails = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<RevealKey, Map<String, Long>> revealedCache = new LinkedHashMap<>(16, 0.75f, true);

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
        var head = repository.head(roomId);
        var page = readPage(roomId, user, query, head.ownerId(), head.lastSeq(),
                repository.oldestCursor(roomId, head.lastSeq()), false);
        replayCounter.increment();
        return page;
    }

    /** 实时订阅热路径：单条 SQL 一致性读取权限、上界与保留下界，命中尾部事件缓存时无需开启显式只读事务。 */
    public EventPage catchupForSubscription(UUID roomId, SessionUser user, EventCatchupQuery query) {
        var state = repository.subscriptionState(roomId, user.userId());
        boolean allowed = "TEACHER".equals(user.role())
                ? user.userId().equals(state.ownerId())
                : "STUDENT".equals(user.role()) && "JOINED".equals(state.memberState());
        if (!allowed) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        long oldest = state.lastSeq() == 0 ? 0 : (state.firstSeq() == null ? state.lastSeq() : state.firstSeq() - 1);
        var page = readPage(roomId, user, query, state.ownerId(), state.lastSeq(), oldest, true);
        websocketCounter.increment();
        return page;
    }

    private List<RoomEvent> subscriptionEvents(UUID room, long after, long head, int limit) {
        long count = Math.min(head - after, limit);
        if (count <= 0) {
            return List.of();
        }
        List<RoomEvent> cached = readCachedRange(room, after, (int) count);
        if (cached != null) {
            return cached;
        }
        // 数据库扫描期间不持有缓存锁，避免不同课堂相互阻塞。
        var events = repository.scan(room, after, head, limit);
        if (events.isEmpty() && after < repository.oldestCursor(room, head)) {
            throw new BusinessException(ErrorCode.CURSOR_EXPIRED);
        }
        if (events.size() == count
                && events.get(0).roomSeq() == after + 1
                && events.get(events.size() - 1).roomSeq() == after + count) {
            storeCachedEvents(room, events);
        }
        return events;
    }

    private List<RoomEvent> readCachedRange(UUID room, long after, int count) {
        synchronized (roomTails) {
            var tail = roomTails.get(room);
            if (tail == null || tail.size() < count) {
                return null;
            }
            var result = new ArrayList<RoomEvent>(count);
            for (int i = 1; i <= count; i++) {
                var event = tail.get(after + i);
                if (event == null) {
                    return null;
                }
                result.add(event);
            }
            return result;
        }
    }

    private void storeCachedEvents(UUID room, List<RoomEvent> events) {
        synchronized (roomTails) {
            var tail = roomTails.computeIfAbsent(room, ignored -> new LinkedHashMap<>());
            for (var event : events) {
                tail.put(event.roomSeq(), event);
            }
            while (tail.size() > MAX_TAIL_EVENTS) {
                tail.remove(tail.keySet().iterator().next());
            }
            while (roomTails.size() > MAX_CACHED_ROOMS) {
                roomTails.remove(roomTails.keySet().iterator().next());
            }
        }
    }

    private Map<String, Long> revealedAtSequences(UUID roomId, long headSeq, boolean subscription) {
        if (!subscription) {
            return repository.revealedAtSequences(roomId, headSeq);
        }
        var key = new RevealKey(roomId, headSeq);
        synchronized (revealedCache) {
            var found = revealedCache.get(key);
            if (found != null) {
                return found;
            }
        }
        var loaded = Map.copyOf(repository.revealedAtSequences(roomId, headSeq));
        synchronized (revealedCache) {
            revealedCache.put(key, loaded);
            while (revealedCache.size() > MAX_REVEAL_ENTRIES) {
                revealedCache.remove(revealedCache.keySet().iterator().next());
            }
        }
        return loaded;
    }

    private EventPage readPage(UUID roomId, SessionUser user, EventCatchupQuery query,
                               String ownerId, long lastSeq, long oldestCursor, boolean subscription) {
        BigInteger currentUpper = BigInteger.valueOf(lastSeq);
        if (query.afterSeq().compareTo(currentUpper) > 0) {
            throw new BusinessException(ErrorCode.CURSOR_AHEAD);
        }
        BigInteger upper = query.untilSeq() == null ? currentUpper : query.untilSeq().min(currentUpper);
        if (query.afterSeq().compareTo(upper) > 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
        long after = query.afterSeq().longValueExact();
        if (after < oldestCursor) {
            throw new BusinessException(ErrorCode.CURSOR_EXPIRED);
        }
        long headSeq = upper.longValueExact();
        var raw = subscription ? subscriptionEvents(roomId, after, headSeq, query.limit())
                : repository.scan(roomId, after, headSeq, query.limit());
        var context = EventProjectionContext.EMPTY;
        if (!user.userId().equals(ownerId) && !raw.isEmpty()) {
            var openedRounds = raw.stream().filter(event -> event.type() == EventType.ROUND_OPENED)
                    .map(event -> event.payload().at("/round/roundId").asText()).collect(Collectors.toSet());
            boolean hasAnswers = raw.stream().anyMatch(event -> event.type() == EventType.ANSWER_ACCEPTED
                    && user.userId().equals(event.payload().path("userId").asText()));
            boolean hasCallText = raw.stream().anyMatch(event -> event.type() == EventType.CALL_TEXT);
            context = new EventProjectionContext(hasAnswers ? revealedAtSequences(roomId, headSeq, subscription) : Map.of(),
                    repository.optionOrders(openedRounds, user.userId()),
                    hasCallText ? repository.callParticipants(roomId, headSeq) : Map.of());
        }
        var events = new ArrayList<EventView>();
        for (var event : raw) {
            projector.project(event, user, ownerId, context).ifPresent(events::add);
        }
        long scannedThrough = raw.isEmpty() ? after : raw.get(raw.size() - 1).roomSeq();
        return new EventPage(events, Long.toString(scannedThrough), Long.toString(headSeq), scannedThrough < headSeq);
    }
}
