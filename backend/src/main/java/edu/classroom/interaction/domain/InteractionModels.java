package edu.classroom.interaction.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import edu.classroom.interaction.InteractionViews.Call;
import edu.classroom.interaction.InteractionViews.Hand;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

public final class InteractionModels {
    private static final String UUID_PATTERN = "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";

    private InteractionModels() {}

    public record HandList(List<Hand> items) {}

    public record MaybeCall(Call call) {}

    public record CallCreate(@NotNull @Pattern(regexp = UUID_PATTERN) String studentId,
        @JsonProperty(value = "handId", required = true) @Pattern(regexp = UUID_PATTERN) String handId) {}

    public enum Action {
        ACCEPT, DECLINE, CONNECTED, SWITCH_TO_TEXT, END;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static Action fromJson(String value) {
            return valueOf(value);
        }
    }

    public record CallAction(@NotNull @Min(1) Integer expectedVersion, @NotNull Action action,
        @Size(max = 200) String reason) {}

    public record TextMessageInput(@NotNull @Size(min = 1, max = 1000) String text) {}

    public record IceServer(List<String> urls, String username, String credential) {}

    public record RtcConfig(List<IceServer> iceServers, Instant expiresAt, String offererId) {}
}
