package edu.classroom.shared.api;
import java.time.Instant;
import java.util.List;
public record ApiError(String code, String message, String requestId, Instant serverTime,
                       List<FieldError> details, boolean retryable) {
    public record FieldError(String field, String reason) {}
    public static ApiError of(ErrorCode code) { return new ApiError(code.name(), code.message(), RequestIds.current(), Instant.now(), List.of(), code.retryable()); }
}
