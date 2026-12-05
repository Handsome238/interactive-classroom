package edu.classroom.classroom;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
import edu.classroom.realtime.application.RateLimitService;
import edu.classroom.realtime.domain.RateLimitScenario;
import edu.classroom.shared.api.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static edu.classroom.classroom.RoomModels.*;

@RestController
@RequestMapping("/api/v1")
public class MembershipController {
    private final CurrentUser current;
    private final MembershipService members;
    private final RateLimitService rateLimits;
    public MembershipController(CurrentUser current, MembershipService members, RateLimitService rateLimits) {
        this.current = current; this.members = members; this.rateLimits = rateLimits;
    }

    @PostMapping("/memberships")
    public ResponseEntity<ApiResponse<JsonNode>> join(@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Join input) {
        var user = current.student();
        // 按账号统计合法格式的加入尝试，包含无效加入码和重试；在业务事务前拒绝超额请求。
        rateLimits.acquire(RateLimitScenario.JOIN_ROOM, user.userId());
        return MutationResponse.of(members.join(user, key, input), 200);
    }

    @GetMapping("/rooms/{roomId}/members")
    public ApiResponse<Page<Member>> list(@PathVariable UUID roomId, @RequestParam(required=false) @Size(min=1,max=1000) String cursor,
            @RequestParam(defaultValue="20") @Min(1) @Max(100) int limit) {
        return ApiResponse.ok(members.list(roomId, current.teacher(), cursor, limit));
    }

    @PostMapping("/rooms/{roomId}/leave")
    public ResponseEntity<ApiResponse<JsonNode>> leave(@PathVariable UUID roomId, @RequestHeader("Idempotency-Key") UUID key) {
        return MutationResponse.of(members.leave(roomId, current.student(), key), 200);
    }

    @PostMapping("/rooms/{roomId}/members/{userId}/kick")
    public ResponseEntity<ApiResponse<JsonNode>> kick(@PathVariable UUID roomId, @PathVariable UUID userId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Kick input) {
        return MutationResponse.of(members.kick(roomId, userId, current.teacher(), key, input), 200);
    }
}
