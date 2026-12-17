package edu.classroom.knowledge;

import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** API-44/45：只在同一个一致性读事务里读取上界、样本与候选题。 */
@Service
public class DiagnosticsService {
    private final DiagnosticsRepository repository;
    private final RoomAccess access;
    private final DiagnosisProperties properties;

    public DiagnosticsService(DiagnosticsRepository repository, RoomAccess access, DiagnosisProperties properties) {
        this.repository = repository;
        this.access = access;
        this.properties = properties;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DiagnosisModels.Diagnostics diagnostics(UUID roomId, SessionUser user) {
        access.requireTeacher(roomId, user);
        long head = repository.head(roomId);
        var thresholds = properties.thresholds();
        var items = repository.aggregates(roomId).stream().map(aggregate -> {
            var outcome = DiagnosisRules.evaluate(aggregate.responses(), aggregate.corrects(), thresholds);
            List<UUID> recommended = repository.recommendedQuestions(user.userId(), aggregate.knowledgePointId(), roomId, 3);
            return new DiagnosisModels.KnowledgeDiagnostic(aggregate.knowledgePointId(), aggregate.name(), aggregate.rounds(),
                aggregate.responses(), aggregate.corrects(), outcome.correctRate(), aggregate.participants(),
                outcome.status().name(), outcome.reason(), recommended);
        }).toList();
        return new DiagnosisModels.Diagnostics(roomId, Long.toString(head), repository.now(), items,
            properties.getRuleVersion());
    }

    /**
     * roundId 指二次测验。两轮都必须已公布，且属于同一知识点、使用不同题目；
     * 否则按契约返回 422 RETEST_INVALID，不返回部分比较结果。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DiagnosisModels.RetestComparison comparison(UUID roomId, UUID roundId, SessionUser user) {
        access.requireTeacher(roomId, user);
        var retest = repository.round(roomId, roundId);
        if (retest == null || !retest.state().equals("REVEALED") || retest.sourceRoundId() == null) invalid();
        var source = sourceRound(roomId, retest.sourceRoundId());
        if (source == null || !source.state().equals("REVEALED")) invalid();
        if (source.questionId().equals(retest.questionId())) invalid();
        UUID retestPoint = repository.knowledgePointOf(retest.questionId(), retest.questionVersion());
        UUID sourcePoint = repository.knowledgePointOf(source.questionId(), source.questionVersion());
        if (retestPoint == null || !retestPoint.equals(sourcePoint)) invalid();
        var pairs = repository.pairs(retest.roundId(), source.roundId());
        var result = RetestCalculator.evaluate(pairs.matched(), pairs.beforeCorrect(), pairs.afterCorrect());
        return new DiagnosisModels.RetestComparison(source.roundId(), retest.roundId(), result.matchedCount(),
            result.beforeRate(), result.afterRate(), result.changePercentagePoints(), result.interpretation());
    }

    private void invalid() { throw new BusinessException(ErrorCode.RETEST_INVALID); }

    /** 源轮次引用来自数据库列；格式异常同样按 RETEST_INVALID 处理，避免泄露内部细节。 */
    private DiagnosticsRepository.RoundRef sourceRound(UUID roomId, String roundId) {
        try {
            return repository.round(roomId, UUID.fromString(roundId));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
