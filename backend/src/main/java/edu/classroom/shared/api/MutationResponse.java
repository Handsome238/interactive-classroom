package edu.classroom.shared.api;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import org.springframework.http.ResponseEntity;

/** 只重放业务数据；信封中的 requestId 和 serverTime 属于本次 HTTP 请求。 */
public final class MutationResponse {
    private MutationResponse() {}

    public static ResponseEntity<ApiResponse<JsonNode>> of(IdempotencyExecutor.Result result, int firstStatus) {
        var response = ResponseEntity.status(result.replayed() ? 200 : firstStatus);
        if (result.replayed()) response.header("X-Idempotent-Replay", "true");
        return response.body(ApiResponse.ok(result.data()));
    }
}
