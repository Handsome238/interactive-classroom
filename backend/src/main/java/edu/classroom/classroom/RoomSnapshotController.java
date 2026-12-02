package edu.classroom.classroom;

import edu.classroom.identity.CurrentUser;
import edu.classroom.shared.api.ApiResponse;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}")
public class RoomSnapshotController {
    private final CurrentUser current;
    private final RoomSnapshotService snapshots;
    public RoomSnapshotController(CurrentUser current, RoomSnapshotService snapshots) { this.current = current; this.snapshots = snapshots; }
    @GetMapping("/snapshot")
    public ApiResponse<RoomSnapshotService.Snapshot> get(@PathVariable UUID roomId) { return ApiResponse.ok(snapshots.read(roomId, current.require())); }
}
