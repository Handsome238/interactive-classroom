package edu.classroom.question;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 题库请求与响应模型；字段名与 docs/spec/openapi.json 的 QuestionWrite/QuestionUpdate/Question 一致。 */
public final class QuestionModels {
    private QuestionModels() {}

    public enum Type { SINGLE, MULTIPLE, TRUE_FALSE }

    public record Option(
            @NotBlank @Size(max = 32) @Pattern(regexp = "[a-z][a-z0-9_]{0,31}") String optionId,
            @NotBlank @Size(max = 500) String text) {}

    /** 新题或完整修订内容：题型、选项、正确集合与知识点一次提交，服务端据此生成不可变版本。 */
    public record Write(
            @NotNull Type type,
            @NotBlank @Size(max = 2000) String stem,
            @NotNull @Size(min = 2, max = 6) List<@Valid Option> options,
            @NotNull @Size(min = 1, max = 6) List<@NotBlank String> correctOptionIds,
            @NotNull @Size(max = 2000) String explanation,
            @NotNull UUID knowledgePointId) {}

    public record Update(@NotNull @Min(1) Integer expectedVersion, @NotNull @Valid Write question) {}

    /** 状态变更的版本校验（VersionRequest）。 */
    public record Version(@NotNull @Min(1) Integer expectedVersion) {}

    /** 仅题目拥有者可读取的题库视图；version 是不可变版本，createdAt 是该版本的创建时间。 */
    public record Question(UUID questionId, int version, boolean archived,
                           @JsonProperty("question") Write question, Instant createdAt) {}

    public record Page<T>(List<T> items, String nextCursor) {}
}
