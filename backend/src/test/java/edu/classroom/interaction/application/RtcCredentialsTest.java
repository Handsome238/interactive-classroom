package edu.classroom.interaction.application;

import edu.classroom.interaction.domain.InteractionModels.IceServer;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RtcCredentialsTest {
    @Test
    void signsCoturnUsernameAndExpiresInTenMinutes() {
        var credentials = new RtcCredentials("stun:media.example:3478", "turn:media.example:3478?transport=udp",
            "test-only-shared-secret");

        var config = credentials.issue(Instant.ofEpochSecond(1796979600), "u1", "teacher");

        assertThat(config.offererId()).isEqualTo("teacher");
        assertThat(config.expiresAt()).isEqualTo(Instant.ofEpochSecond(1796980200));
        assertThat(config.iceServers()).containsExactly(
            new IceServer(List.of("stun:media.example:3478"), null, null),
            new IceServer(List.of("turn:media.example:3478?transport=udp"), "1796980200:u1", "1ET+zakkrnzDB46le9lk5jgN2us="));
    }

    @Test
    void rejectsTurnWithoutASecret() {
        var credentials = new RtcCredentials("", "turn:media.example:3478", "");

        assertThatThrownBy(() -> credentials.issue(Instant.EPOCH, "u1", "teacher"))
            .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }
}
