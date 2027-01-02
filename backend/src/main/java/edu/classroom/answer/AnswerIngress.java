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
 * 同一课堂同一轮的并发请求共用一次写锁。首个请求负责交给事务服务，
 * 其余请求在事务外等待，避免占满数据库连接池。不同实例仍由 MySQL 排序。
 */
@Component
public class AnswerIngress {
    private static final int MAX_BATCH = 64;
    private final ConcurrentMap<Round, Group> pending = new ConcurrentHashMap<>();
    private final AnswerService singles;
    private final AnswerBatchWriter batches;

    public AnswerIngress(AnswerService singles, AnswerBatchWriter batches) {
        this.singles = singles;
        this.batches = batches;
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

    public Submitted submit(UUID roomId, UUID roundId, SessionUser user, UUID key, Submit input) {
        var round = new Round(roomId, roundId);
        var entry = new Entry(user, key, input, RequestIds.current());
        var candidate = new Group();
        var group = pending.compute(round, (ignored, current) -> {
            var target = current == null || current.entries.size() >= MAX_BATCH ? candidate : current;
            target.entries.add(entry);
            return target;
        });
        if (group == candidate) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(6));
            // 条件删除与 compute 互斥。替换过的满组不再接收新请求。
            pending.remove(round, group);
            try {
                var results = group.entries.size() == 1 ? Batch.EMPTY
                        : batches.write(round, group.entries);
                // 只有事务代理成功提交后才通知等待者。
                group.results.complete(results);
            } catch (Throwable failure) {
                group.results.completeExceptionally(failure);
                throw failure;
            }
        }
        var batch = group.results.join();
        Long wait = batch.denied().get(user.userId());
        if (wait != null) throw new RateLimitedException(wait);
        var result = batch.accepted().get(entry);
        // 同一用户的重试、已提交、非法选项或不满足资格的请求独立处理，保留原错误和重放语义。
        return result != null ? result : singles.submit(roomId, roundId, user, key, input);
    }
}
