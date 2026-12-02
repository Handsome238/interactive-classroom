package edu.classroom.classroom;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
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
    public MembershipController(CurrentUser current, MembershipService members) { this.current = current; this.members = members; }

    @PostMapping("/memberships")
    public ResponseEntity<ApiResponse<JsonNode>> join(@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Join input) {
        return MutationResponse.of(members.join(current.student(), key, input), 200);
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
