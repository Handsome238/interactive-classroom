package edu.classroom.answer;

import jakarta.validation.constraints.*;
import java.util.List;
import java.util.UUID;

/** 轮次请求模型；字段与 docs/spec/openapi.json 的 RoundCreate/VersionRequest 一致。 */
public final class RoundModels {
    private RoundModels() {}

    public record Create(
            @NotNull UUID questionId,
            @NotNull @Min(1) Integer questionVersion,
            @NotNull @Min(10) @Max(1800) Integer durationSeconds,
            @NotNull Boolean shuffleOptions,
            UUID sourceRoundId) {}

    public record Version(@NotNull @Min(1) Integer expectedVersion) {}

    public record Page<T>(List<T> items, String nextCursor) {}
}
