package edu.classroom.answer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.application.RoundStatisticsProvider;
import edu.classroom.shared.api.BusinessException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * 接入 C 的 100ms 合并窗口：实现该 SPI 后，教师端会自动收到 stats.updated 推送。
 * 推送内容与 API-31 同构，并且总是覆盖调用方要求的 throughSeq。
 */
@Component
public class RoundStatisticsProviderAdapter implements RoundStatisticsProvider {
    private final StatisticsService statistics;
    private final ObjectMapper mapper;

    public RoundStatisticsProviderAdapter(StatisticsService statistics, ObjectMapper mapper) {
        this.statistics = statistics; this.mapper = mapper;
    }

    @Override
    public Optional<JsonNode> statistics(UUID roomId, SessionUser teacher, String throughSeq) {
        try {
            return Optional.of(mapper.valueToTree(statistics.statisticsForPush(roomId, teacher, throughSeq)));
        } catch (BusinessException e) {
            // 尚未发布轮次或权限已变化时没有可推送的统计；推送失败不影响答题与事件记录。
            return Optional.empty();
        }
    }
}
