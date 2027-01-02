package edu.classroom.answer;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import edu.classroom.identity.SessionUser;
import edu.classroom.shared.api.RequestIds;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnswerIngressTest {
    @BeforeAll
    static void initMdc() {
        RequestIds.current();
    }
    @Test
    void concurrentArrivalsDuringInFlightWriteCoalesceIntoNextBatchWithoutParallelLocking() throws Exception {
        var singles = mock(AnswerService.class);
        var batches = mock(AnswerBatchWriter.class);
        var ingress = new AnswerIngress(singles, batches, TimeUnit.MILLISECONDS.toNanos(60));
        var room = UUID.randomUUID();
        var round = UUID.randomUUID();
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var activeWrites = new AtomicInteger();
        var maxActiveWrites = new AtomicInteger();
        var batchSizes = new CopyOnWriteArrayList<Integer>();

        when(batches.write(any(), anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<AnswerIngress.Entry> entries = List.copyOf(inv.getArgument(1));
            int current = activeWrites.incrementAndGet();
            maxActiveWrites.accumulateAndGet(current, Math::max);
            batchSizes.add(entries.size());
            try {
                if (batchSizes.size() == 1) {
                    firstEntered.countDown();
                    assertThat(releaseFirst.await(5, TimeUnit.SECONDS)).isTrue();
                }
                var accepted = new HashMap<AnswerIngress.Entry, AnswerModels.Submitted>();
                for (var entry : entries) {
                    accepted.put(entry, new AnswerModels.Submitted(
                            new IdempotencyExecutor.Result(JsonNodeFactory.instance.objectNode().put("u", entry.user().userId()), false), false));
                }
                return new AnswerIngress.Batch(accepted, Map.of());
            } finally {
                activeWrites.decrementAndGet();
            }
        });

        var pool = Executors.newFixedThreadPool(6);
        try {
            var barrier = new CyclicBarrier(2);
            var u1 = new SessionUser("u1", "u1", "STUDENT");
            var u2 = new SessionUser("u2", "u2", "STUDENT");
            var k1 = UUID.randomUUID();
            var k2 = UUID.randomUUID();
            var body = new AnswerModels.Submit(List.of("a"));
            var firstWave = List.of(
                    pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return ingress.submit(room, round, u1, k1, body); }),
                    pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return ingress.submit(room, round, u2, k2, body); })
            );
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var secondWave = List.of(
                    pool.submit(() -> submit(ingress, room, round, "u3")),
                    pool.submit(() -> submit(ingress, room, round, "u4")),
                    pool.submit(() -> submit(ingress, room, round, "u5"))
            );
            Thread.sleep(30);
            releaseFirst.countDown();
            for (var future : firstWave) assertThat(future.get(5, TimeUnit.SECONDS)).isNotNull();
            for (var future : secondWave) assertThat(future.get(5, TimeUnit.SECONDS)).isNotNull();
            assertThat(maxActiveWrites.get()).isEqualTo(1);
            assertThat(batchSizes).containsExactly(2, 3);
            verifyNoInteractions(singles);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void failedBatchDoesNotHangSubsequentWaitingGroup() throws Exception {
        var singles = mock(AnswerService.class);
        var batches = mock(AnswerBatchWriter.class);
        var ingress = new AnswerIngress(singles, batches, TimeUnit.MILLISECONDS.toNanos(60));
        var room = UUID.randomUUID();
        var round = UUID.randomUUID();
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var calls = new AtomicInteger();

        when(batches.write(any(), anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<AnswerIngress.Entry> entries = List.copyOf(inv.getArgument(1));
            if (calls.incrementAndGet() == 1) {
                firstEntered.countDown();
                assertThat(releaseFirst.await(5, TimeUnit.SECONDS)).isTrue();
                throw new IllegalStateException("simulated db error");
            }
            var accepted = new HashMap<AnswerIngress.Entry, AnswerModels.Submitted>();
            for (var entry : entries) {
                accepted.put(entry, new AnswerModels.Submitted(
                        new IdempotencyExecutor.Result(JsonNodeFactory.instance.objectNode().put("u", entry.user().userId()), false), false));
            }
            return new AnswerIngress.Batch(accepted, Map.of());
        });

        var pool = Executors.newFixedThreadPool(4);
        try {
            var barrier = new CyclicBarrier(2);
            var u1 = new SessionUser("u1", "u1", "STUDENT");
            var u2 = new SessionUser("u2", "u2", "STUDENT");
            var k1 = UUID.randomUUID();
            var k2 = UUID.randomUUID();
            var body = new AnswerModels.Submit(List.of("a"));
            var failingA = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return ingress.submit(room, round, u1, k1, body); });
            var failingB = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return ingress.submit(room, round, u2, k2, body); });
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var nextA = pool.submit(() -> submit(ingress, room, round, "u3"));
            var nextB = pool.submit(() -> submit(ingress, room, round, "u4"));
            Thread.sleep(30);
            releaseFirst.countDown();
            assertThatThrownBy(() -> failingA.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> failingB.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(nextA.get(5, TimeUnit.SECONDS)).isNotNull();
            assertThat(nextB.get(5, TimeUnit.SECONDS)).isNotNull();
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static AnswerModels.Submitted submit(AnswerIngress ingress, UUID room, UUID round, String userId) {
        return ingress.submit(room, round, new SessionUser(userId, userId, "STUDENT"),
                UUID.randomUUID(), new AnswerModels.Submit(List.of("a")));
    }
}
