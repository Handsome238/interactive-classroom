package edu.classroom.realtime.domain;

import java.time.Instant;

public record PresenceNotification(String roomId, String ownerId, String userId, boolean online,
                                   Instant observedAt, String sourceInstanceId) {
}
