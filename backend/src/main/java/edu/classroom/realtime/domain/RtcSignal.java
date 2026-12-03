package edu.classroom.realtime.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

public record RtcSignal(int v, String msgId, String roomId, String callId, String senderId, String receiverId,
                        String type, String negotiationId, Instant expiresAt, JsonNode signal) {
}
