package edu.classroom.realtime.application;

import edu.classroom.realtime.domain.OutboxNotification;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

@Component
public class RoomWakeupDispatcher {
    private final ConcurrentHashMap<String, RoomSubscriptions> rooms = new ConcurrentHashMap<>();

    /** 回调接收十进制上界，仅安排增量扫描；关闭注册即释放活跃课堂。 */
    public Subscription register(String roomId, Consumer<String> callback) {
        String room = UUID.fromString(roomId).toString();
        var registration = new Registration(java.util.Objects.requireNonNull(callback));
        var subscriptions = rooms.compute(room, (key, existing) -> {
            var state = existing == null ? new RoomSubscriptions() : existing;
            state.listeners.add(registration);
            return state;
        });
        Subscription subscription = () -> rooms.computeIfPresent(room, (key, state) -> {
            state.listeners.remove(registration);
            return state.listeners.isEmpty() ? null : state;
        });
        try {
            synchronized (subscriptions) {
                if (subscriptions.observedSeq > 0) {
                    callback.accept(Long.toString(subscriptions.observedSeq));
                }
            }
        } catch (RuntimeException e) {
            subscription.close();
            throw e;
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
        synchronized (subscriptions) {
            if (upperBound <= subscriptions.observedSeq) {
                return;
            }
            RuntimeException failure = null;
            for (var registration : subscriptions.listeners) {
                try {
                    registration.callback.accept(Long.toString(upperBound));
                } catch (RuntimeException e) {
                    failure = e;
                }
            }
            if (failure != null) {
                // 失败时不推进上界，允许重投或巡检再次唤醒。
                throw failure;
            }
            subscriptions.observedSeq = upperBound;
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
        private final CopyOnWriteArrayList<Registration> listeners = new CopyOnWriteArrayList<>();
        private volatile long observedSeq;
    }

    private static final class Registration {
        private final Consumer<String> callback;

        private Registration(Consumer<String> callback) {
            this.callback = callback;
        }
    }
}
