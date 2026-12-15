package edu.classroom.question;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
import edu.classroom.shared.api.ApiResponse;
import edu.classroom.shared.api.MutationResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static edu.classroom.question.QuestionModels.*;

/** API-07～11：题库查询、创建、按版本读取、修订与归档。 */
@RestController
@RequestMapping("/api/v1/questions")
public class QuestionController {
    private final CurrentUser current;
    private final QuestionService questions;

    public QuestionController(CurrentUser current, QuestionService questions) {
        this.current = current; this.questions = questions;
    }

    @GetMapping
    public ApiResponse<Page<Question>> list(
            @RequestParam(required = false) @Size(min = 1, max = 1000) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
            @RequestParam(required = false) UUID knowledgePointId,
            @RequestParam(defaultValue = "false") boolean archived) {
        return ApiResponse.ok(questions.list(current.require(), cursor, limit, knowledgePointId, archived));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<JsonNode>> create(@RequestHeader("Idempotency-Key") UUID key,
            @Valid @RequestBody Write input) {
        return MutationResponse.of(questions.create(current.teacher(), key, input), 201);
    }

    @GetMapping("/{questionId}")
    public ApiResponse<Question> get(@PathVariable UUID questionId,
            @RequestParam(required = false) @Min(1) Integer version) {
        return ApiResponse.ok(questions.get(questionId, current.teacher(), version));
    }

    @PutMapping("/{questionId}")
    public ResponseEntity<ApiResponse<JsonNode>> update(@PathVariable UUID questionId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Update input) {
        return MutationResponse.of(questions.update(questionId, current.teacher(), key, input), 200);
    }

    @PostMapping("/{questionId}/archive")
    public ResponseEntity<ApiResponse<JsonNode>> archive(@PathVariable UUID questionId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Version input) {
        return MutationResponse.of(questions.archive(questionId, current.teacher(), key, input), 200);
    }
}
