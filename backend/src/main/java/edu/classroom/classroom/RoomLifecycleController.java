package edu.classroom.classroom;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
import edu.classroom.shared.api.*;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}")
public class RoomLifecycleController {
    private final CurrentUser current;
    private final RoomLifecycleService lifecycle;
    public RoomLifecycleController(CurrentUser current, RoomLifecycleService lifecycle) { this.current = current; this.lifecycle = lifecycle; }

    @PostMapping("/start")
    public ResponseEntity<ApiResponse<JsonNode>> start(@PathVariable UUID roomId, @RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody RoomModels.Version input) {
        return MutationResponse.of(lifecycle.start(roomId, current.teacher(), key, input), 200);
    }

    @PostMapping("/end")
    public ResponseEntity<ApiResponse<JsonNode>> end(@PathVariable UUID roomId, @RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody RoomModels.Version input) {
        return MutationResponse.of(lifecycle.end(roomId, current.teacher(), key, input), 200);
    }
}
