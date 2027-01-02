package edu.classroom.answer;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
import edu.classroom.shared.api.ApiResponse;
import edu.classroom.shared.api.MutationResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static edu.classroom.answer.AnswerModels.*;

/** API-29/30/32：提交正式答案、查询本人作答、教师查看作答明细。 */
@RestController
@RequestMapping("/api/v1/rooms/{roomId}/rounds/{roundId}/answers")
public class AnswerController {
    private final CurrentUser current;
    private final AnswerService answers;

    private final AnswerIngress ingress;

    public AnswerController(CurrentUser current, AnswerService answers, AnswerIngress ingress) {
        this.ingress = ingress;
        this.current = current; this.answers = answers;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<JsonNode>> submit(@PathVariable UUID roomId, @PathVariable UUID roundId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Submit input) {
        var user = current.student();
        var submitted = ingress.submit(roomId, roundId, user, key, input);
        // 同键重放由 MutationResponse 返回 200；不同键命中同一份已有答案同样属于"逻辑重复成功"。
        return MutationResponse.of(submitted.result(), submitted.logicalReplay() ? 200 : 201);
    }

    @GetMapping("/me")
    public ApiResponse<MaybeAnswer> me(@PathVariable UUID roomId, @PathVariable UUID roundId) {
        return ApiResponse.ok(answers.me(roomId, roundId, current.require()));
    }

    @GetMapping
    public ApiResponse<Page<AnswerRecord>> page(@PathVariable UUID roomId, @PathVariable UUID roundId,
            @RequestParam(required = false) @Size(min = 1, max = 1000) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return ApiResponse.ok(answers.page(roomId, roundId, current.require(), cursor, limit));
    }
}
