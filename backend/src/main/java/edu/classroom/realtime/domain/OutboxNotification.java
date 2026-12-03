package edu.classroom.realtime.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 跨实例通知只携带定位事件所需的元数据。 */
public record OutboxNotification(String eventId, String roomId, String roomSeq,
                                 int schemaVersion, Instant occurredAt, String traceId) {
    public OutboxNotification {
        eventId = UUID.fromString(eventId).toString();
        roomId = UUID.fromString(roomId).toString();
        if (roomSeq == null || !roomSeq.matches("[1-9][0-9]*") || Long.parseLong(roomSeq) <= 0) {
            throw new IllegalArgumentException("Invalid room sequence");
        }
        if (schemaVersion < 1 || traceId == null || traceId.isBlank()) {
            throw new IllegalArgumentException("Invalid notification metadata");
        }
        Objects.requireNonNull(occurredAt, "occurredAt");
    }
}
