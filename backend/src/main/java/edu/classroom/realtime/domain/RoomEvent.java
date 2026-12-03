package edu.classroom.realtime.domain;

import com.fasterxml.jackson.databind.JsonNode;
import edu.classroom.shared.event.EventType;
import java.time.Instant;

public record RoomEvent(String eventId, String roomId, long roomSeq, EventType type,
                        Instant occurredAt, int schemaVersion, JsonNode payload) {
}
