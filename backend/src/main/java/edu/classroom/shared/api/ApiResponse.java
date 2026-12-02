package edu.classroom.shared.api;
import java.time.Instant;
public record ApiResponse<T>(String code, T data, String requestId, Instant serverTime) {
    public static <T> ApiResponse<T> ok(T data) { return new ApiResponse<>("OK", data, RequestIds.current(), Instant.now()); }
}
