package edu.classroom.realtime.application;

import edu.classroom.realtime.domain.OutboxNotification;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

@Component
public class RoomWakeupDispatcher {
    private final ConcurrentHashMap<String, RoomSubscriptions> rooms = new ConcurrentHashMap<>();

    /** 回调接收十进制上界，仅安排增量扫描；关闭注册即释放活跃课堂。 */
    public Subscription register(String roomId, Consumer<String> callback) {
        String room = UUID.fromString(roomId).toString();
        var registration = new Registration(java.util.Objects.requireNonNull(callback));
        long[] catchupSeq = new long[1];
        rooms.compute(room, (key, existing) -> {
            var state = existing == null ? new RoomSubscriptions() : existing;
            synchronized (state) {
                state.listeners.add(registration);
                catchupSeq[0] = Math.max(state.observedSeq, state.maxInFlight());
            }
            return state;
        });
        Subscription subscription = () -> rooms.computeIfPresent(room, (key, state) -> {
            synchronized (state) {
                state.listeners.remove(registration);
                return state.listeners.isEmpty() ? null : state;
            }
        });
        if (catchupSeq[0] > 0) {
            try {
                callback.accept(Long.toString(catchupSeq[0]));
            } catch (RuntimeException e) {
                subscription.close();
                throw e;
            }
        }
        return subscription;
    }

    public void dispatch(OutboxNotification notification) {
        wakeup(notification.roomId(), notification.roomSeq());
    }

    public void wakeup(String roomId, String roomSeq) {
        var subscriptions = rooms.get(roomId);
        if (subscriptions == null) {
            return;
        }
        long upperBound = Long.parseLong(roomSeq);
        InFlight token;
        java.util.List<Registration> listeners;
        synchronized (subscriptions) {
            if (upperBound <= subscriptions.observedSeq) {
                return;
            }
            token = new InFlight(upperBound);
            subscriptions.inFlight.add(token);
            listeners = java.util.List.copyOf(subscriptions.listeners);
        }
        // 回调会获取连接锁，必须在房间锁外执行。
        RuntimeException failure = null;
        boolean completed = false;
        try {
            for (var registration : listeners) {
                try {
                    registration.callback.accept(Long.toString(upperBound));
                } catch (RuntimeException e) {
                    failure = e;
                }
            }
            completed = true;
        } finally {
            synchronized (subscriptions) {
                subscriptions.inFlight.remove(token);
                if (completed && failure == null && upperBound > subscriptions.observedSeq) {
                    subscriptions.observedSeq = upperBound;
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    public Map<String, String> activeRooms() {
        var snapshot = new HashMap<String, String>();
        rooms.forEach((room, state) -> snapshot.put(room, Long.toString(state.observedSeq)));
        return Map.copyOf(snapshot);
    }

    @FunctionalInterface
    public interface Subscription extends AutoCloseable {
        @Override
        void close();
    }

    private static final class RoomSubscriptions {
        private final java.util.List<Registration> listeners = new java.util.ArrayList<>();
        private final java.util.List<InFlight> inFlight = new java.util.ArrayList<>();
        private volatile long observedSeq;

        private long maxInFlight() {
            long max = 0;
            for (var token : inFlight) {
                max = Math.max(max, token.upperBound);
            }
            return max;
        }
    }

    private static final class InFlight {
        private final long upperBound;

        private InFlight(long upperBound) {
            this.upperBound = upperBound;
        }
    }

    private static final class Registration {
        private final Consumer<String> callback;

        private Registration(Consumer<String> callback) {
            this.callback = callback;
        }
    }
}
