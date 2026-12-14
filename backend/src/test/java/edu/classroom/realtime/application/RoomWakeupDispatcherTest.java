package edu.classroom.realtime.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import edu.classroom.realtime.persistence.RoomSequenceRepository;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 回归用例：监听者回调不得在 RoomSubscriptions 监视器内执行。
 *
 * <p>回调链会进入连接的 connection.lock；若 wakeup 在监视器内回调，会与 connection.lock 形成
 * 锁顺序反转，使网关执行器的线程全部停摆，之后所有新连接被 1013 关闭
 * （复现与线程栈见 docs/test-reports/h-member-verification.md）。
 */
class RoomWakeupDispatcherTest {
    private static final String ROOM = "11111111-1111-4111-8111-111111111111";

    @Test
    void aBlockedListenerDoesNotBlockRegisteringAnotherListener() throws Exception {
        var dispatcher = new RoomWakeupDispatcher();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        dispatcher.register(ROOM, sequence -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });

        var waker = new Thread(() -> dispatcher.wakeup(ROOM, "1"), "waker");
        waker.setDaemon(true);
        waker.start();
        assertThat(entered.await(2, TimeUnit.SECONDS)).as("回调应已开始执行").isTrue();

        var registered = new AtomicBoolean(false);
        var registrar = new Thread(() -> {
            dispatcher.register(ROOM, sequence -> { });
            registered.set(true);
        }, "registrar");
        registrar.setDaemon(true);
        registrar.start();

        registrar.join(2000);

        assertThat(registrar.isAlive()).as("回调执行期间注册新监听者不应被监视器阻塞").isFalse();
        assertThat(registered).isTrue();

        release.countDown();
        waker.join(2000);
    }

    @Test
    void wakeupDeliversTheUpperBoundAndAdvancesIt() {
        var dispatcher = new RoomWakeupDispatcher();
        var observed = new AtomicReference<String>();
        dispatcher.register(ROOM, observed::set);

        dispatcher.wakeup(ROOM, "7");

        assertThat(observed.get()).isEqualTo("7");
        assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "7");
    }

    @Test
    void aFailingListenerDoesNotAdvanceTheUpperBound() {
        var dispatcher = new RoomWakeupDispatcher();
        dispatcher.register(ROOM, sequence -> { throw new IllegalStateException("boom"); });

        assertThatThrownBy(() -> dispatcher.wakeup(ROOM, "5")).isInstanceOf(IllegalStateException.class);
        assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "0");
    }

    @Test
    void aNewListenerReceivesTheAlreadyObservedUpperBound() {
        var dispatcher = new RoomWakeupDispatcher();
        dispatcher.register(ROOM, sequence -> { });
        dispatcher.wakeup(ROOM, "3");

        var late = new AtomicReference<String>();
        dispatcher.register(ROOM, late::set);

        assertThat(late.get()).isEqualTo("3");
    }

    @Test
    void aListenerRegisteredDuringInFlightWakeupCatchesUpWithoutFutureEvents() throws Exception {
        var dispatcher = new RoomWakeupDispatcher();
        var fifth = new PausedWakeup();
        dispatcher.register(ROOM, seq -> {
            if ("5".equals(seq)) { fifth.pause(); }
        });
        dispatcher.wakeup(ROOM, "4");

        var late = new ArrayList<String>();
        var wakeup = fifth.start(dispatcher, "5");
        try {
            dispatcher.register(ROOM, late::add);
            assertThat(late).containsExactly("5");
            assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "4");
        } finally {
            fifth.release.countDown();
        }
        wakeup.get(5, TimeUnit.SECONDS);
        assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "5");

        var sequences = mock(RoomSequenceRepository.class);
        when(sequences.findLastSequences(Set.of(ROOM))).thenReturn(Map.of(ROOM, "5"));
        new MissingEventReconciler(dispatcher, sequences).reconcileOnce();
        assertThat(late).containsExactly("5");
    }

    @Test
    void aFailedInFlightWakeupDoesNotAdvanceObservedSeqWhenAnotherListenerRegistersConcurrently() throws Exception {
        var dispatcher = new RoomWakeupDispatcher();
        var fifth = new PausedWakeup();
        var fail = new AtomicBoolean(true);
        dispatcher.register(ROOM, seq -> {
            if ("5".equals(seq) && fail.getAndSet(false)) {
                fifth.pause();
                throw new IllegalStateException("temporary failure");
            }
        });
        dispatcher.wakeup(ROOM, "4");

        var late = new ArrayList<String>();
        var wakeup = fifth.start(dispatcher, "5");
        try {
            dispatcher.register(ROOM, late::add);
            assertThat(late).containsExactly("5");
        } finally {
            fifth.release.countDown();
        }
        assertThatThrownBy(() -> wakeup.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
        assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "4");
        var afterFailure = new ArrayList<String>();
        dispatcher.register(ROOM, afterFailure::add);
        assertThat(afterFailure).containsExactly("4");

        dispatcher.wakeup(ROOM, "5");
        assertThat(afterFailure).containsExactly("4", "5");
        assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "5");
    }

    @Test
    void overlappingInFlightWakeupsTrackMaximumUpperBoundIndependently() throws Exception {
        var dispatcher = new RoomWakeupDispatcher();
        var fifth = new PausedWakeup();
        var sixth = new PausedWakeup();
        dispatcher.register(ROOM, seq -> {
            if ("5".equals(seq)) { fifth.pause(); }
            if ("6".equals(seq)) { sixth.pause(); }
        });
        dispatcher.wakeup(ROOM, "4");

        var higher = sixth.start(dispatcher, "6");
        var lower = fifth.start(dispatcher, "5");
        try {
            var late = new ArrayList<String>();
            dispatcher.register(ROOM, late::add);
            assertThat(late).containsExactly("6");
            assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "4");
            sixth.release.countDown();
            higher.get(5, TimeUnit.SECONDS);
            assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "6");
        } finally {
            sixth.release.countDown();
            fifth.release.countDown();
        }
        lower.get(5, TimeUnit.SECONDS);
        assertThat(dispatcher.activeRooms()).containsEntry(ROOM, "6");
    }

    private static final class PausedWakeup {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        private FutureTask<Void> start(RoomWakeupDispatcher dispatcher, String seq) throws InterruptedException {
            var task = new FutureTask<Void>(() -> dispatcher.wakeup(ROOM, seq), null);
            new Thread(task, "wakeup-" + seq).start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            return task;
        }

        private void pause() {
            entered.countDown();
            try {
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
