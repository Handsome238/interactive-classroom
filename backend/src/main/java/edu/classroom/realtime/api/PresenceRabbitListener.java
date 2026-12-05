package edu.classroom.realtime.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.rabbitmq.client.Channel;
import edu.classroom.realtime.application.PresenceNotifier;
import edu.classroom.realtime.domain.PresenceNotification;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "app.realtime", name = "rabbit-listener-enabled", havingValue = "true", matchIfMissing = true)
public class PresenceRabbitListener {
    private static final Logger LOG = LoggerFactory.getLogger(PresenceRabbitListener.class);
    private final ObjectReader reader;
    private final PresenceNotifier notifier;

    public PresenceRabbitListener(ObjectMapper mapper, PresenceNotifier notifier) {
        reader = mapper.readerFor(PresenceNotification.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
        this.notifier = notifier;
    }

    @RabbitListener(queues = "classroom.presence.${app.instance-id}",
            autoStartup = "${app.realtime.rabbit-listener-enabled:true}", ackMode = "MANUAL")
    public void onMessage(Message message, Channel channel, @Header(AmqpHeaders.DELIVERY_TAG) long tag) throws IOException {
        PresenceNotification notification;
        try {
            notification = reader.readValue(message.getBody());
            if (notification == null || notification.observedAt() == null || notification.sourceInstanceId() == null
                    || !notification.sourceInstanceId().matches("[a-zA-Z0-9_-]{1,64}")) { throw new IllegalArgumentException(); }
            UUID.fromString(notification.roomId()); UUID.fromString(notification.ownerId()); UUID.fromString(notification.userId());
        } catch (IOException | IllegalArgumentException e) {
            LOG.warn("Rejected presence notification: code=INVALID_NOTIFICATION");
            channel.basicNack(tag, false, false);
            return;
        }
        try {
            notifier.receive(notification);
        } catch (RuntimeException e) {
            channel.basicNack(tag, false, true);
            return;
        }
        channel.basicAck(tag, false);
    }
}
