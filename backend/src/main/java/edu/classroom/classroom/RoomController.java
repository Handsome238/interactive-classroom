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
@RequestMapping("/api/v1/rooms")
public class RoomController {
    private final CurrentUser current;
    private final RoomService rooms;
    public RoomController(CurrentUser current, RoomService rooms) { this.current = current; this.rooms = rooms; }

    @PostMapping
    public ResponseEntity<ApiResponse<JsonNode>> create(@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Create input) {
        return MutationResponse.of(rooms.create(current.teacher(), key, input), 201);
    }

    @GetMapping
    public ApiResponse<Page<Room>> list(@RequestParam(required=false) @Size(min=1,max=1000) String cursor,
            @RequestParam(defaultValue="20") @Min(1) @Max(100) int limit, @RequestParam(required=false) State state) {
        return ApiResponse.ok(rooms.list(current.require(), cursor, limit, state));
    }

    @GetMapping("/{roomId}")
    public ApiResponse<Room> get(@PathVariable UUID roomId) { return ApiResponse.ok(rooms.get(roomId, current.require())); }

    @PatchMapping("/{roomId}")
    public ResponseEntity<ApiResponse<JsonNode>> update(@PathVariable UUID roomId, @RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody Update input) {
        return MutationResponse.of(rooms.update(roomId, current.teacher(), key, input), 200);
    }
}
