package edu.classroom.knowledge;

import edu.classroom.identity.CurrentUser;
import edu.classroom.shared.api.ApiResponse;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}")
public class DiagnosticsController {
    private final CurrentUser current;
    private final DiagnosticsService service;

    public DiagnosticsController(CurrentUser current, DiagnosticsService service) {
        this.current = current;
        this.service = service;
    }

    @GetMapping("/diagnostics")
    public ApiResponse<DiagnosisModels.Diagnostics> diagnostics(@PathVariable UUID roomId) {
        return ApiResponse.ok(service.diagnostics(roomId, current.teacher()));
    }

    @GetMapping("/rounds/{roundId}/comparison")
    public ApiResponse<DiagnosisModels.RetestComparison> comparison(@PathVariable UUID roomId, @PathVariable UUID roundId) {
        return ApiResponse.ok(service.comparison(roomId, roundId, current.teacher()));
    }
}
