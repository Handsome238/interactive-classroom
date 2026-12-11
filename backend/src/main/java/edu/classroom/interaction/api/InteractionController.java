package edu.classroom.interaction.api;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.identity.CurrentUser;
import edu.classroom.interaction.application.InteractionService;
import edu.classroom.interaction.domain.InteractionModels.CallAction;
import edu.classroom.interaction.domain.InteractionModels.CallCreate;
import edu.classroom.interaction.domain.InteractionModels.HandList;
import edu.classroom.interaction.domain.InteractionModels.MaybeCall;
import edu.classroom.interaction.domain.InteractionModels.RtcConfig;
import edu.classroom.interaction.domain.InteractionModels.TextMessageInput;
import edu.classroom.shared.api.ApiResponse;
import edu.classroom.shared.api.MutationResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}")
public class InteractionController {
    private final CurrentUser current;
    private final InteractionService interaction;

    public InteractionController(CurrentUser current, InteractionService interaction) {
        this.current = current;
        this.interaction = interaction;
    }

    @PostMapping("/hands")
    public ResponseEntity<ApiResponse<JsonNode>> raiseHand(@PathVariable UUID roomId, @RequestHeader("Idempotency-Key") UUID key) {
        var creation = interaction.raiseHand(roomId, current.student(), key);
        return MutationResponse.of(creation.result(), creation.created() ? 201 : 200);
    }

    @DeleteMapping("/hands/me")
    public ResponseEntity<ApiResponse<JsonNode>> cancelHand(@PathVariable UUID roomId, @RequestHeader("Idempotency-Key") UUID key) {
        return MutationResponse.of(interaction.cancelHand(roomId, current.student(), key), 200);
    }

    @GetMapping("/hands")
    public ApiResponse<HandList> hands(@PathVariable UUID roomId) {
        return ApiResponse.ok(interaction.hands(roomId, current.require()));
    }

    @PostMapping("/calls")
    public ResponseEntity<ApiResponse<JsonNode>> invite(@PathVariable UUID roomId, @RequestHeader("Idempotency-Key") UUID key,
                                                        @Valid @RequestBody CallCreate input) {
        var creation = interaction.invite(roomId, current.teacher(), key, input);
        return MutationResponse.of(creation.result(), creation.created() ? 201 : 200);
    }

    @GetMapping("/calls/current")
    public ApiResponse<MaybeCall> currentCall(@PathVariable UUID roomId) {
        return ApiResponse.ok(interaction.currentCall(roomId, current.require()));
    }

    @PatchMapping("/calls/{callId}")
    public ResponseEntity<ApiResponse<JsonNode>> changeCall(@PathVariable UUID roomId, @PathVariable UUID callId,
        @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody CallAction input) {
        return MutationResponse.of(interaction.changeCall(roomId, callId, current.require(), key, input), 200);
    }

    @GetMapping("/calls/{callId}/rtc-config")
    public ResponseEntity<ApiResponse<RtcConfig>> rtcConfig(@PathVariable UUID roomId, @PathVariable UUID callId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(ApiResponse.ok(interaction.rtcConfig(roomId, callId, current.require())));
    }

    @PostMapping("/calls/{callId}/messages")
    public ResponseEntity<ApiResponse<JsonNode>> sendMessage(@PathVariable UUID roomId, @PathVariable UUID callId,
        @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody TextMessageInput input) {
        return MutationResponse.of(interaction.sendMessage(roomId, callId, current.require(), key, input), 201);
    }
}
