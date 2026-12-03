package edu.classroom.realtime.application;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.SessionUser;
import java.util.Optional;
import java.util.UUID;

/** B 模块返回带 throughSeq 与 generatedAt 的教师统计快照。 */
public interface RoundStatisticsProvider {
    Optional<JsonNode> statistics(UUID roomId, SessionUser teacher, String throughSeq);
}
