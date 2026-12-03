package edu.classroom.realtime.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.rabbitmq.client.Channel;
import edu.classroom.realtime.application.RoomWakeupDispatcher;
import edu.classroom.realtime.domain.OutboxNotification;
import java.io.IOException;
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
public class RoomEventRabbitListener {
    private static final Logger LOG = LoggerFactory.getLogger(RoomEventRabbitListener.class);
    private final ObjectReader reader;
    private final RoomWakeupDispatcher dispatcher;

    public RoomEventRabbitListener(ObjectMapper mapper, RoomWakeupDispatcher dispatcher) {
        reader = mapper.readerFor(OutboxNotification.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.dispatcher = dispatcher;
    }

    @RabbitListener(queues = "classroom.gateway.${app.instance-id}",
            autoStartup = "${app.realtime.rabbit-listener-enabled:true}", ackMode = "MANUAL")
    public void onMessage(Message message, Channel channel, @Header(AmqpHeaders.DELIVERY_TAG) long tag) throws IOException {
        OutboxNotification notification;
        try {
            notification = reader.readValue(message.getBody());
            if (notification == null) {
                throw new IllegalArgumentException("Missing notification");
            }
        } catch (IOException | IllegalArgumentException e) {
            LOG.warn("Rejected room notification: code=INVALID_NOTIFICATION");
            channel.basicNack(tag, false, false);
            return;
        }
        try {
            dispatcher.dispatch(notification);
        } catch (RuntimeException e) {
            LOG.warn("Room notification dispatch failed: code=WAKEUP_FAILED");
            channel.basicNack(tag, false, true);
            return;
        }
        channel.basicAck(tag, false);
    }
}
