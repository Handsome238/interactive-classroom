package edu.classroom.answer;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
import edu.classroom.question.RoundViews;
import edu.classroom.shared.api.ApiResponse;
import edu.classroom.shared.api.MutationResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static edu.classroom.answer.RoundModels.*;

/** API-23～28：建轮次、列出与读取、发布、截止、公布。 */
@RestController
@RequestMapping("/api/v1/rooms/{roomId}/rounds")
public class RoundController {
    private final CurrentUser current;
    private final RoundService rounds;

    public RoundController(CurrentUser current, RoundService rounds) { this.current = current; this.rounds = rounds; }

    @PostMapping
    public ResponseEntity<ApiResponse<JsonNode>> create(@PathVariable UUID roomId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Create input) {
        return MutationResponse.of(rounds.create(roomId, current.teacher(), key, input), 201);
    }

    @GetMapping
    public ApiResponse<Page<RoundViews.Round>> list(@PathVariable UUID roomId,
            @RequestParam(required = false) @Size(min = 1, max = 1000) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return ApiResponse.ok(rounds.list(roomId, current.require(), cursor, limit));
    }

    @GetMapping("/{roundId}")
    public ApiResponse<RoundViews.Round> get(@PathVariable UUID roomId, @PathVariable UUID roundId) {
        return ApiResponse.ok(rounds.get(roomId, roundId, current.require()));
    }

    @PostMapping("/{roundId}/open")
    public ResponseEntity<ApiResponse<JsonNode>> open(@PathVariable UUID roomId, @PathVariable UUID roundId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Version input) {
        return MutationResponse.of(rounds.open(roomId, roundId, current.teacher(), key, input), 200);
    }

    @PostMapping("/{roundId}/close")
    public ResponseEntity<ApiResponse<JsonNode>> close(@PathVariable UUID roomId, @PathVariable UUID roundId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Version input) {
        return MutationResponse.of(rounds.close(roomId, roundId, current.teacher(), key, input), 200);
    }

    @PostMapping("/{roundId}/reveal")
    public ResponseEntity<ApiResponse<JsonNode>> reveal(@PathVariable UUID roomId, @PathVariable UUID roundId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Version input) {
        return MutationResponse.of(rounds.reveal(roomId, roundId, current.teacher(), key, input), 200);
    }
}
