package edu.classroom.observability;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
import edu.classroom.observability.ObservabilityModels.Observability;
import edu.classroom.observability.ObservabilityModels.TelemetryInput;
import edu.classroom.realtime.application.RateLimitService;
import edu.classroom.realtime.domain.RateLimitScenario;
import edu.classroom.shared.api.ApiResponse;
import edu.classroom.shared.api.MutationResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** API-46 读取课堂演示看板、API-47 上报端到端观测样本；均为只读业务语义。 */
@RestController
@RequestMapping("/api/v1/rooms/{roomId}")
public class ObservabilityController {
    private final CurrentUser current;
    private final ObservabilityService service;
    private final RateLimitService rateLimits;

    public ObservabilityController(CurrentUser current, ObservabilityService service, RateLimitService rateLimits) {
        this.current = current;
        this.service = service;
        this.rateLimits = rateLimits;
    }

    /** 教师看板轮询：每会话每秒最多 1 次，超限返回 429 并给出 Retry-After。 */
    @GetMapping("/observability")
    public ApiResponse<Observability> observability(@PathVariable UUID roomId, HttpSession session) {
        var user = current.teacher();
        rateLimits.acquire(RateLimitScenario.OBSERVABILITY, session.getId());
        return ApiResponse.ok(service.snapshot(roomId, user));
    }

    /** 观测上报：每会话每秒最多 5 条；样本只用于演示观测，正式验收由可信压测控制器保存原始样本。 */
    @PostMapping("/telemetry")
    public ResponseEntity<ApiResponse<JsonNode>> telemetry(@PathVariable UUID roomId, HttpSession session,
                                                           @RequestHeader("Idempotency-Key") UUID key,
                                                           @Valid @RequestBody TelemetryInput input) {
        var user = current.require();
        rateLimits.acquire(RateLimitScenario.TELEMETRY, session.getId());
        return MutationResponse.of(service.telemetry(roomId, user, key, input), 200);
    }
}
