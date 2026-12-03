package edu.classroom.realtime.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

public record WireEnvelope(int v, String type, String msgId, String replyTo, String roomId,
                           Instant sentAt, JsonNode payload) {
}
