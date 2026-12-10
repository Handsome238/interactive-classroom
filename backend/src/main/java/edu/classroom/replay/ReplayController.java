package edu.classroom.replay;

import edu.classroom.identity.CurrentUser;
import edu.classroom.shared.api.ApiResponse;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/replay")
public class ReplayController {
    private final CurrentUser current;
    private final ReplayService replay;

    public ReplayController(CurrentUser current, ReplayService replay) {
        this.current = current;
        this.replay = replay;
    }

    @GetMapping
    public ApiResponse<ReplayModels.Manifest> manifest(@PathVariable UUID roomId) {
        return ApiResponse.ok(replay.manifest(roomId, current.require()));
    }

    @GetMapping("/snapshot")
    public ApiResponse<ReplayModels.Snapshot> snapshot(@PathVariable UUID roomId, @RequestParam String atSeq) {
        return ApiResponse.ok(replay.locate(roomId, current.require(), atSeq));
    }
}
