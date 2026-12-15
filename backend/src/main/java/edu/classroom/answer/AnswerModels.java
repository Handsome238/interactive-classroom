package edu.classroom.answer;

import edu.classroom.shared.idempotency.IdempotencyExecutor;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 作答请求与响应模型；字段与 docs/spec/openapi.json 的 AnswerRequest/Answer/AnswerRecord 一致。 */
public final class AnswerModels {
    private AnswerModels() {}

    public record Submit(@NotNull @Size(min = 1, max = 6) List<@NotBlank String> selectedOptionIds) {}

    /** 持久化成功后的回执；roomSeq 是十进制字符串，学生公布前 isCorrect 为 null。 */
    public record Answer(UUID answerId, UUID roundId, List<String> selectedOptionIds, Instant acceptedAt,
                         String roomSeq, Boolean isCorrect) {}

    public record MaybeAnswer(Answer answer) {}

    public record AnswerRecord(UUID userId, String displayName, Answer answer) {}

    public record Page<T>(List<T> items, String nextCursor) {}

    /** 服务层结果：replayed 表示同键重放，logicalReplay 表示不同键命中同一份已有答案。 */
    public record Submitted(IdempotencyExecutor.Result result, boolean logicalReplay) {}
}
