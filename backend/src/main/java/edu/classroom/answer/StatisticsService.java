package edu.classroom.answer;

import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.question.RoundViews;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.math.BigInteger;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/**
 * 教师统计：口径固定为"唯一答案行数"，正确率为正确人数除以已提交人数。
 * 分母为 0 时返回 null（空样本），不返回 0，避免界面把"还没有人作答"画成 0% 正确率。
 * 缓存携带 throughSeq；请求带 minSeq 时缓存必须覆盖该序号，否则回库重算。
 */
@Service
public class StatisticsService {
    private final AnswerRepository answers;
    private final RoundRepository rounds;
    private final RoomAccess access;
    private final StatisticsStore store;
    private final JdbcTemplate jdbc;
    private final RoundViews views;

    public StatisticsService(AnswerRepository answers, RoundRepository rounds, RoomAccess access, StatisticsStore store,
                             JdbcTemplate jdbc, RoundViews views) {
        this.views = views;
        this.answers = answers; this.rounds = rounds; this.access = access; this.store = store; this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RoundViews.Statistics statistics(UUID roomId, UUID roundId, SessionUser user, String minSeq) {
        access.requireTeacher(roomId, user);
        var row = rounds.find(roomId, roundId);
        long upper = upperBound(roomId);
        BigInteger required = sequence(minSeq);
        if (required != null && required.compareTo(BigInteger.valueOf(upper)) > 0)
            throw new BusinessException(ErrorCode.CURSOR_AHEAD);

        var cached = store.find(roundId);
        if (cached.isPresent() && covers(cached.get().throughSeq(), upper, required)) return cached(cached.get());

        var computed = compute(roomId, row, upper);
        store.save(computed);
        return computed;
    }

    /** 统计推送用的入口：始终针对最近一次已发布轮次，throughSeq 取调用方要求覆盖的序号之后的上界。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RoundViews.Statistics statisticsForPush(UUID roomId, SessionUser teacher, String throughSeq) {
        var roundId = views.latestPublishedId(roomId, upperBound(roomId)).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return statistics(roomId, UUID.fromString(roundId), teacher, throughSeq);
    }

    private RoundViews.Statistics compute(UUID roomId, RoundRepository.Row row, long upper) {
        UUID roundId = UUID.fromString(row.roundId());
        var stored = answers.ofRound(roomId, roundId);
        int submitted = stored.size();
        int correct = (int) stored.stream().filter(AnswerRepository.Stored::correct).count();
        int eligible = row.eligibleCount();
        var counts = new LinkedHashMap<String, Integer>();
        row.options().forEach(option -> counts.put(option.optionId(), 0));
        for (var answer : stored) {
            for (String optionId : answer.selected()) {
                // 选项次数：多选时各选项人数之和可以大于提交人数，界面分别标注"人数"和"选项次数"。
                counts.computeIfPresent(optionId, (key, value) -> value + 1);
            }
        }
        return new RoundViews.Statistics(row.roundId(), eligible, submitted, correct, eligible - submitted,
                eligible == 0 ? null : (double) submitted / eligible,
                submitted == 0 ? null : (double) correct / submitted,
                counts.entrySet().stream().map(entry -> new RoundViews.OptionCount(entry.getKey(), entry.getValue())).toList(),
                Long.toString(upper), rounds.now(), "LIVE");
    }

    /** 缓存覆盖判定：必须覆盖当前已提交上界，且覆盖调用方要求的 minSeq。 */
    private static boolean covers(String cachedThrough, long upper, BigInteger required) {
        BigInteger through = new BigInteger(cachedThrough);
        return through.compareTo(BigInteger.valueOf(upper)) >= 0
                && (required == null || through.compareTo(required) >= 0);
    }

    private static RoundViews.Statistics cached(RoundViews.Statistics value) {
        return new RoundViews.Statistics(value.roundId(), value.eligibleCount(), value.submittedCount(), value.correctCount(),
                value.unansweredCount(), value.participationRate(), value.correctRate(), value.optionCounts(),
                value.throughSeq(), value.generatedAt(), "CACHED");
    }

    private long upperBound(UUID roomId) {
        Long last = jdbc.query("SELECT last_seq FROM classroom_writer WHERE room_id=?", (r, n) -> r.getLong(1), roomId.toString())
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
        return last;
    }

    private static BigInteger sequence(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            BigInteger parsed = new BigInteger(value);
            if (parsed.signum() < 0) throw new BusinessException(ErrorCode.VALIDATION_FAILED);
            return parsed;
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        }
    }
}

