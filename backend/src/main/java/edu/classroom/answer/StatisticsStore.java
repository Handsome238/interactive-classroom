package edu.classroom.answer;

import edu.classroom.question.RoundViews;
import java.util.Optional;
import java.util.UUID;

/**
 * 统计快照缓存。缓存只是加速：未命中、过期或 Redis 不可用时都从数据库一致性视图重算，
 * 已提交答案始终以数据库为准。
 */
public interface StatisticsStore {
    Optional<RoundViews.Statistics> find(UUID roundId);

    void save(RoundViews.Statistics statistics);
}
