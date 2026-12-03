package edu.classroom.realtime.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import edu.classroom.realtime.application.RoomWakeupDispatcher;
import edu.classroom.realtime.domain.OutboxNotification;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RoomEventRabbitListenerTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final String room = UUID.randomUUID().toString();
    private RoomWakeupDispatcher dispatcher;
    private RoomEventRabbitListener listener;
    private Channel channel;

    @BeforeEach
    void setUp() {
        dispatcher = new RoomWakeupDispatcher();
        listener = new RoomEventRabbitListener(mapper, dispatcher);
        channel = mock(Channel.class);
    }

    @Test
    void dispatchesBeforeManualAckAndAcceptsDuplicateAndOutOfOrderNotifications() throws Exception {
        var observed = new ArrayList<String>();
        dispatcher.register(room, seq -> {
            verifyNoInteractions(channel);
            observed.add(seq);
        });
        listener.onMessage(message("9"), channel, 41);
        verify(channel).basicAck(41, false);
        listener.onMessage(message("9"), channel, 42);
        listener.onMessage(message("8"), channel, 43);
        verify(channel).basicAck(42, false);
        verify(channel).basicAck(43, false);
        verifyNoMoreInteractions(channel);
        assertThat(observed).containsExactly("9");
        assertThat(dispatcher.activeRooms()).containsEntry(room, "9");
    }

    @Test
    void malformedUnknownAndMissingMetadataAreRejectedWithoutRequeue() throws Exception {
        listener.onMessage(new Message("invalid-json".getBytes(StandardCharsets.UTF_8), new MessageProperties()), channel, 1);
        var extraField = mapper.readTree(mapper.writeValueAsBytes(notification("1")));
        ((com.fasterxml.jackson.databind.node.ObjectNode) extraField).put("payload", "private-answer-body");
        listener.onMessage(new Message(mapper.writeValueAsBytes(extraField), new MessageProperties()), channel, 2);
        listener.onMessage(new Message("{}".getBytes(StandardCharsets.UTF_8), new MessageProperties()), channel, 3);
        listener.onMessage(new Message("null".getBytes(StandardCharsets.UTF_8), new MessageProperties()), channel, 4);
        for (long tag = 1; tag <= 4; tag++) {
            verify(channel).basicNack(tag, false, false);
        }
        verifyNoMoreInteractions(channel);
    }

    @Test
    void temporaryCallbackFailureRequeuesAndDoesNotAdvanceObservedSequence() throws Exception {
        var failed = new java.util.concurrent.atomic.AtomicBoolean(true);
        var successfulSubscriber = new ArrayList<String>();
        dispatcher.register(room, seq -> {
            if (failed.getAndSet(false)) {
                throw new IllegalStateException("temporary callback failure");
            }
        });
        dispatcher.register(room, successfulSubscriber::add);
        Message message = message("5");
        listener.onMessage(message, channel, 1);
        verify(channel).basicNack(1, false, true);
        assertThat(dispatcher.activeRooms()).containsEntry(room, "0");
        listener.onMessage(message, channel, 2);
        verify(channel).basicAck(2, false);
        verifyNoMoreInteractions(channel);
        assertThat(successfulSubscriber).containsExactly("5", "5");
        assertThat(dispatcher.activeRooms()).containsEntry(room, "5");
    }

    private OutboxNotification notification(String seq) {
        return new OutboxNotification(UUID.randomUUID().toString(), room, seq, 1, Instant.now(), UUID.randomUUID().toString());
    }

    private Message message(String seq) throws Exception {
        return new Message(mapper.writeValueAsBytes(notification(seq)), new MessageProperties());
    }
}
