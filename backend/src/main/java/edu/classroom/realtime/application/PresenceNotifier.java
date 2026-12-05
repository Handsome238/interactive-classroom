package edu.classroom.realtime.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.realtime.domain.PresenceNotification;
import edu.classroom.realtime.domain.WireEnvelope;
import edu.classroom.shared.api.BusinessException;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PresenceNotifier {
    private static final Logger LOG = LoggerFactory.getLogger(PresenceNotifier.class);
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final RealtimeConnectionRegistry connections;
    private final GatewaySessionVerifier sessions;
    private final RoomAccess access;
    private final Clock clock;
    private final String instanceId;

    public PresenceNotifier(RabbitTemplate rabbit, ObjectMapper mapper, RealtimeConnectionRegistry connections,
                            GatewaySessionVerifier sessions, RoomAccess access, Clock clock,
                            @Value("${app.instance-id}") String instanceId) {
        this.rabbit = rabbit; this.mapper = mapper.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.connections = connections; this.sessions = sessions; this.access = access;
        this.clock = clock; this.instanceId = instanceId;
    }

    public void notifyChanged(String roomId, String ownerId, String userId, boolean online) {
        var notification = new PresenceNotification(roomId, ownerId, userId, online, clock.instant(), instanceId);
        deliver(notification);
        try {
            var properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            properties.setDeliveryMode(MessageDeliveryMode.NON_PERSISTENT);
            properties.setExpiration("15000");
            rabbit.send(PresenceMessagingConfiguration.EXCHANGE, "", new Message(mapper.writeValueAsBytes(notification), properties));
        } catch (AmqpException | JsonProcessingException e) {
            LOG.warn("Presence broadcast unavailable: roomId={}", roomId);
        }
    }

    public void receive(PresenceNotification notification) {
        if (!instanceId.equals(notification.sourceInstanceId())) { deliver(notification); }
    }

    private void deliver(PresenceNotification notification) {
        var envelope = new WireEnvelope(1, "presence.changed", UUID.randomUUID().toString(), null,
                notification.roomId(), clock.instant(), mapper.valueToTree(Map.of("userId", notification.userId(),
                "online", notification.online(), "observedAt", notification.observedAt())));
        for (var peer : connections.peers()) {
            if (!notification.roomId().equals(peer.roomId().get())
                    || !notification.ownerId().equals(peer.session().user().userId())
                    || !sessions.valid(peer.session())) { continue; }
            try {
                access.requireTeacher(UUID.fromString(notification.roomId()), peer.session().user());
            } catch (BusinessException e) { continue; }
            peer.send().accept(envelope);
        }
    }
}
