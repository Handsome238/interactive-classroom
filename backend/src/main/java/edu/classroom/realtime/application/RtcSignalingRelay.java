package edu.classroom.realtime.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.infrastructure.messaging.MessagingConfiguration;
import edu.classroom.realtime.domain.GatewaySession;
import edu.classroom.realtime.domain.RateLimitScenario;
import edu.classroom.realtime.domain.RtcSignal;
import edu.classroom.realtime.domain.WireEnvelope;
import edu.classroom.realtime.persistence.RtcCallRepository;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import java.time.Clock;
import java.util.UUID;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RtcSignalingRelay {
    private final RtcCallRepository calls;
    private final RoomAccess access;
    private final RtcNegotiationStore negotiations;
    private final RateLimitService limits;
    private final PresenceService presence;
    private final RealtimeConnectionRegistry connections;
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String instanceId;

    public RtcSignalingRelay(RtcCallRepository calls, RoomAccess access, RtcNegotiationStore negotiations,
                             RateLimitService limits, PresenceService presence, RealtimeConnectionRegistry connections,
                             RabbitTemplate rabbit, ObjectMapper mapper, Clock clock,
                             @Value("${app.instance-id}") String instanceId) {
        this.calls = calls; this.access = access; this.negotiations = negotiations; this.limits = limits;
        this.presence = presence; this.connections = connections; this.rabbit = rabbit; this.mapper = mapper;
        this.clock = clock; this.instanceId = instanceId;
    }

    public void relay(GatewaySession session, String roomId, String type, String msgId, JsonNode payload) {
        limits.acquire(RateLimitScenario.RTC_SIGNALING, session.sessionId());
        validatePayload(type, payload);
        String callId = ProtocolValues.uuid(payload.path("callId").asText());
        String negotiation = ProtocolValues.uuid(payload.path("negotiationId").asText());
        access.requireMember(UUID.fromString(roomId), session.user(), false);
        var call = calls.find(roomId, callId);
        String receiver = validateCall(call, session.user().userId(), type);
        var expires = clock.instant().plusSeconds(30);
        boolean current = type.equals("rtc.offer") ? negotiations.offer(callId, negotiation, expires)
                : negotiations.matches(callId, negotiation);
        if (!current) { throw new BusinessException(ErrorCode.CALL_STATE_INVALID); }
        ObjectNode signal = payload.deepCopy();
        signal.remove(java.util.List.of("callId", "negotiationId"));
        var message = new RtcSignal(1, msgId, roomId, callId, session.user().userId(), receiver,
                type, negotiation, expires, signal);
        deliver(message);
        for (String instance : presence.instances(roomId, receiver)) {
            if (!instance.equals(instanceId)) {
                try {
                    var properties = new MessageProperties();
                    properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
                    properties.setMessageId(msgId);
                    properties.setDeliveryMode(MessageDeliveryMode.NON_PERSISTENT);
                    properties.setExpiration("30000");
                    rabbit.send(MessagingConfiguration.RTC, instance, new Message(mapper.writeValueAsBytes(message), properties));
                } catch (Exception e) {
                    throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
                }
            }
        }
    }

    public void receive(RtcSignal signal) {
        if (signal.expiresAt() == null || !clock.instant().isBefore(signal.expiresAt())) { return; }
        if (signal.v() != 1 || signal.expiresAt().isAfter(clock.instant().plusSeconds(31))) { ProtocolValues.invalid(); }
        ProtocolValues.uuid(signal.msgId()); ProtocolValues.uuid(signal.roomId()); ProtocolValues.uuid(signal.callId());
        ProtocolValues.uuid(signal.senderId()); ProtocolValues.uuid(signal.receiverId()); ProtocolValues.uuid(signal.negotiationId());
        var payload = signal.signal().deepCopy();
        if (!(payload instanceof ObjectNode object)) { ProtocolValues.invalid(); return; }
        object.put("callId", signal.callId()).put("negotiationId", signal.negotiationId());
        validatePayload(signal.type(), object);
        String receiver = validateCall(calls.find(signal.roomId(), signal.callId()), signal.senderId(), signal.type());
        if (!receiver.equals(signal.receiverId())) { throw new BusinessException(ErrorCode.CALL_FORBIDDEN); }
        boolean current = signal.type().equals("rtc.offer")
                ? negotiations.offer(signal.callId(), signal.negotiationId(), signal.expiresAt())
                : negotiations.matches(signal.callId(), signal.negotiationId());
        if (current) { deliver(signal); }
    }

    private void deliver(RtcSignal signal) {
        ObjectNode payload = signal.signal().deepCopy();
        payload.put("callId", signal.callId()).put("negotiationId", signal.negotiationId()).put("senderId", signal.senderId());
        connections.deliver(signal.roomId(), signal.receiverId(), new WireEnvelope(1, signal.type(), signal.msgId(), null,
                signal.roomId(), clock.instant(), payload));
    }

    private String validateCall(RtcCallRepository.Call call, String sender, String type) {
        String receiver = call.receiver(sender);
        if (call.expired() || (!call.state().equals("CONNECTING") && !call.state().equals("ACTIVE")) || !call.mediaMode().equals("AUDIO")) {
            throw new BusinessException(ErrorCode.CALL_STATE_INVALID);
        }
        if ((type.equals("rtc.offer") && !sender.equals(call.teacherId()))
                || (type.equals("rtc.answer") && !sender.equals(call.studentId()))) {
            throw new BusinessException(ErrorCode.CALL_FORBIDDEN);
        }
        return receiver;
    }

    private void validatePayload(String type, JsonNode payload) {
        if (type.equals("rtc.offer") || type.equals("rtc.answer")) {
            ProtocolValues.fields(payload, "callId", "negotiationId", "sdp");
            ProtocolValues.text(payload, "sdp", 1, 32768);
        } else if (type.equals("rtc.ice")) {
            ProtocolValues.fields(payload, "callId", "negotiationId", "candidate", "sdpMid", "sdpMLineIndex");
            ProtocolValues.text(payload, "candidate", 0, 4096);
            if ((!payload.path("sdpMid").isNull() && !payload.path("sdpMid").isTextual())
                    || (!payload.path("sdpMLineIndex").isNull() && (!payload.path("sdpMLineIndex").isIntegralNumber()
                    || !payload.path("sdpMLineIndex").canConvertToInt() || payload.path("sdpMLineIndex").asInt() < 0))) {
                ProtocolValues.invalid();
            }
        } else { ProtocolValues.invalid(); }
    }
}
