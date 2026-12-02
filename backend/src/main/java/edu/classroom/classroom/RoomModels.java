package edu.classroom.classroom;

import edu.classroom.identity.SessionUser;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class RoomModels {
    private RoomModels() {}
    public enum State { CREATED, RUNNING, ENDED }
    public record Create(@NotBlank @Size(max=100) String title, @NotNull @Min(1) @Max(200) Integer capacity) {}
    public record Update(@NotNull @Min(1) Integer expectedVersion, @NotBlank @Size(max=100) String title,
                         @NotNull @Min(1) @Max(200) Integer capacity) {}
    public record Version(@NotNull @Min(1) Integer expectedVersion) {}
    public record Join(@NotNull @Pattern(regexp="[0-9]{6}") String joinCode) {}
    public record Kick(@NotBlank @Size(max=200) String reason) {}
    public record Page<T>(List<T> items, String nextCursor) {}
    public record Room(UUID roomId, String title, UUID ownerId, State state, int version, int capacity,
                       String joinCode, Instant createdAt, Instant endedAt) {
        public Room forUser(SessionUser user) {
            return new Room(roomId, title, ownerId, state, version, capacity,
                user.role().equals("TEACHER") && ownerId.toString().equals(user.userId()) ? joinCode : null, createdAt, endedAt);
        }
    }
    public record Member(SessionUser user, String membershipState, boolean online, Instant presenceObservedAt, Instant joinedAt) {}
    public record Membership(Room room, Member member) {}
}
