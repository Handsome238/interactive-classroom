package edu.classroom.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
import edu.classroom.shared.api.ApiResponse;
import edu.classroom.shared.api.MutationResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/knowledge-points")
public class KnowledgePointController {
    private final CurrentUser current;
    private final KnowledgePointService knowledge;

    public KnowledgePointController(CurrentUser current, KnowledgePointService knowledge) {
        this.current = current;
        this.knowledge = knowledge;
    }

    @GetMapping
    public ApiResponse<KnowledgeModels.Points> list() { return ApiResponse.ok(knowledge.list(current.teacher())); }

    @PostMapping
    public ResponseEntity<ApiResponse<JsonNode>> create(@RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody KnowledgeModels.Input input) {
        return MutationResponse.of(knowledge.create(current.teacher(), key, input), 201);
    }
}
