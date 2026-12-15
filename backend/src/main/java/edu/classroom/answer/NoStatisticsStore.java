package edu.classroom.answer;

import edu.classroom.question.RoundViews;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 关闭缓存时的空实现：全部请求走数据库一致性视图，freshness 始终为 LIVE。 */
@Component
@ConditionalOnProperty(name = "app.rounds.statistics-cache-enabled", havingValue = "false")
public class NoStatisticsStore implements StatisticsStore {
    @Override
    public Optional<RoundViews.Statistics> find(UUID roundId) { return Optional.empty(); }

    @Override
    public void save(RoundViews.Statistics statistics) { }
}
