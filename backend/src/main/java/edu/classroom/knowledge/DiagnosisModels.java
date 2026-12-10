package edu.classroom.knowledge;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** API-44/45 的响应模型；字段顺序与 OpenAPI 的 Diagnostics/RetestComparison 一致。 */
public final class DiagnosisModels {
    private DiagnosisModels() {}

    public record KnowledgeDiagnostic(UUID knowledgePointId, String name, int roundCount, int responseCount, int correctCount,
                                      Double correctRate, int participantCount, String status, String reason,
                                      List<UUID> recommendedQuestionIds) {}

    public record Diagnostics(UUID roomId, String throughSeq, Instant generatedAt, List<KnowledgeDiagnostic> items,
                              String ruleVersion) {}

    public record RetestComparison(UUID sourceRoundId, UUID retestRoundId, int matchedCount, Double beforeRate,
                                   Double afterRate, Double changePercentagePoints, String interpretation) {}
}
