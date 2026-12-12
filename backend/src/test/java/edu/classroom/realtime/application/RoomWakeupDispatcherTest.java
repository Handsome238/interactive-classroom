package edu.classroom.realtime.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CountDownLatch;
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
}
