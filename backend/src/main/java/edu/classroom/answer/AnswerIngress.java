package edu.classroom.answer;

import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.application.RateLimitedException;
import edu.classroom.shared.api.RequestIds;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import org.springframework.stereotype.Component;
import static edu.classroom.answer.AnswerModels.*;

/**
 * 同一课堂同一轮的并发请求按组提交共用一次写锁。每个实例同一轮次最多一个事务在写库，
 * 写库期间到达的新请求自动归入下一批，避免在课堂行锁上堆积连接和碎片事务。不同实例仍由 MySQL 排序。
 */
@Component
public class AnswerIngress {
    private static final int MAX_BATCH = 200;
    private static final long DEFAULT_COALESCE_NANOS = TimeUnit.MILLISECONDS.toNanos(12);
    private final ConcurrentMap<Round, RoundQueue> queues = new ConcurrentHashMap<>();
    private final AnswerService singles;
    private final AnswerBatchWriter batches;
    private final long coalesceNanos;

    @org.springframework.beans.factory.annotation.Autowired
    public AnswerIngress(AnswerService singles, AnswerBatchWriter batches) {
        this(singles, batches, DEFAULT_COALESCE_NANOS);
    }

    AnswerIngress(AnswerService singles, AnswerBatchWriter batches, long coalesceNanos) {
        this.singles = singles;
        this.batches = batches;
        this.coalesceNanos = coalesceNanos;
    }

    public record Round(UUID roomId, UUID roundId) {}
    public record Entry(SessionUser user, UUID key, Submit input, String traceId) {}

    public record Batch(Map<Entry, Submitted> accepted, Map<String, Long> denied) {
        static final Batch EMPTY = new Batch(Map.of(), Map.of());
    }

    private static final class Group {
        final List<Entry> entries = new ArrayList<>();
        final CompletableFuture<Batch> results = new CompletableFuture<>();
    }

    private static final class RoundQueue {
        boolean running;
        Group pending;
        final Deque<Group> ready = new ArrayDeque<>();
    }

    public Submitted submit(UUID roomId, UUID roundId, SessionUser user, UUID key, Submit input) {
        var round = new Round(roomId, roundId);
        var entry = new Entry(user, key, input, RequestIds.current());
        Group group;
        boolean leader;
        RoundQueue queue;
        while (true) {
            queue = queues.computeIfAbsent(round, ignored -> new RoundQueue());
            synchronized (queue) {
                if (queues.get(round) != queue) {
                    continue;
                }
                if (queue.pending == null) {
                    queue.pending = new Group();
                }
                group = queue.pending;
                group.entries.add(entry);
                if (group.entries.size() >= MAX_BATCH) {
                    queue.ready.addLast(group);
                    queue.pending = null;
                }
                leader = !queue.running;
                if (leader) {
                    queue.running = true;
                }
                break;
            }
        }
        if (leader) {
            drain(round, queue);
        }
        Batch batch;
        try {
            batch = group.results.join();
        } catch (CompletionException error) {
            if (error.getCause() instanceof RuntimeException runtime) throw runtime;
            if (error.getCause() instanceof Error fatal) throw fatal;
            throw error;
        }
        Long wait = batch.denied().get(user.userId());
        if (wait != null) throw new RateLimitedException(wait);
        var result = batch.accepted().get(entry);
        // 同一用户的重试、已提交、非法选项或不满足资格的请求独立处理，保留原错误和重放语义。
        return result != null ? result : singles.submit(roomId, roundId, user, key, input);
    }

    private void drain(Round round, RoundQueue queue) {
        boolean first = true;
        while (true) {
            if (first) {
                // 线程池/锁唤醒可能遗留 unpark 许可，按单调时钟循环等待避免 0ms 提前返回。
                long deadline = System.nanoTime() + coalesceNanos;
                for (long remaining = coalesceNanos; remaining > 0; remaining = deadline - System.nanoTime()) {
                    LockSupport.parkNanos(remaining);
                }
                first = false;
            }
            Group current;
            synchronized (queue) {
                current = queue.ready.pollFirst();
                if (current == null) {
                    current = queue.pending;
                    queue.pending = null;
                }
                if (current == null) {
                    queue.running = false;
                    queues.remove(round, queue);
                    return;
                }
            }
            try {
                var results = current.entries.size() == 1 ? Batch.EMPTY
                        : batches.write(round, current.entries);
                // 只有事务代理成功提交后才通知等待者。
                current.results.complete(results);
            } catch (Throwable failure) {
                current.results.completeExceptionally(failure);
            }
        }
    }
}
