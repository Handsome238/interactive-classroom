package edu.classroom.realtime.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.infrastructure.messaging.MessagingConfiguration;
import edu.classroom.realtime.RealtimeDatabase;
import edu.classroom.realtime.domain.OutboxBackoffPolicy;
import edu.classroom.realtime.persistence.OutboxRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OutboxPublisherTest {
    private RealtimeDatabase db;
    private RabbitTemplate rabbit;
    private ObjectMapper mapper;
    private SimpleMeterRegistry registry;
    private OutboxPublisher publisher;
    private Instant now;

    @BeforeEach
    void setUp() {
        db = new RealtimeDatabase();
        rabbit = mock(RabbitTemplate.class);
        mapper = new ObjectMapper().findAndRegisterModules();
        registry = new SimpleMeterRegistry();
        now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        publisher = new OutboxPublisher(new OutboxRepository(db.jdbc), rabbit, mapper, registry,
                new RealtimeProperties(), "app-a", Clock.fixed(now, ZoneOffset.UTC), Duration.ofMillis(1));
    }

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void acknowledgedPublishContainsExactlySixMetadataFieldsAndPersistentProperties() throws Exception {
        String id = db.addEvent(9_007_199_254_740_993L, now.minusSeconds(10));
        var sent = new AtomicReference<Message>();
        doAnswer(invocation -> {
            sent.set(invocation.getArgument(2));
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(eq(MessagingConfiguration.EVENTS), eq("room." + db.roomId), any(Message.class), any(CorrelationData.class));

        publisher.publishOnce();

        assertThat(db.status(id)).isEqualTo("PUBLISHED");
        var properties = sent.get().getMessageProperties();
        assertThat(properties.getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
        assertThat(properties.getMessageId()).isEqualTo(id);
        assertThat(properties.getContentType()).isEqualTo("application/json");
        var json = mapper.readTree(sent.get().getBody());
        var fields = new HashSet<String>();
        json.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("eventId", "roomId", "roomSeq", "schemaVersion", "occurredAt", "traceId");
        assertThat(json.get("eventId").asText()).isEqualTo(id);
        assertThat(json.get("roomId").asText()).isEqualTo(db.roomId);
        assertThat(json.get("roomSeq").isTextual()).isTrue();
        assertThat(json.get("roomSeq").asText()).isEqualTo("9007199254740993");
        assertThat(new String(sent.get().getBody(), java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("private-answer-body");
        verify(rabbit).setMandatory(true);
        publisher.publishOnce();
        verify(rabbit, times(1)).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }

    @ParameterizedTest
    @CsvSource({"NACK,BROKER_NACK", "RETURNED,UNROUTABLE", "TIMEOUT,CONFIRM_TIMEOUT", "EXCEPTION,PUBLISH_ERROR"})
    void failuresRemainRetryableAndFollowCappedBackoff(String outcome, String errorCode) {
        String id = db.addEvent(1, now.minusSeconds(10));
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            if (outcome.equals("EXCEPTION")) {
                throw new AmqpException("test publish failure");
            }
            if (outcome.equals("RETURNED")) {
                correlation.setReturned(new ReturnedMessage(invocation.getArgument(2), 312, "NO_ROUTE",
                        MessagingConfiguration.EVENTS, "room." + db.roomId));
            }
            if (!outcome.equals("TIMEOUT")) {
                correlation.getFuture().complete(new CorrelationData.Confirm(!outcome.equals("NACK"), null));
            }
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        int[] delays = {1, 2, 5, 10, 30, 30, 30};
        for (int index = 0; index < delays.length; index++) {
            db.makeDue(id);
            publisher.publishOnce();
            assertThat(db.status(id)).isEqualTo("PENDING");
            var row = db.jdbc.queryForMap("SELECT attempts, next_attempt_at, lease_owner, lease_until, published_at, last_error_code FROM outbox WHERE event_id = ?", id);
            assertThat(row.get("attempts")).isEqualTo(index + 1);
            assertThat(((Timestamp) row.get("next_attempt_at")).toInstant()).isEqualTo(now.plusSeconds(delays[index]));
            assertThat(row.get("lease_owner")).isNull();
            assertThat(row.get("lease_until")).isNull();
            assertThat(row.get("published_at")).isNull();
            assertThat(row.get("last_error_code")).isEqualTo(errorCode);
        }
    }

    @Test
    void lateConfirmAfterTimeoutCannotMarkPendingEventPublished() {
        String id = db.addEvent(1, now.minusSeconds(10));
        var correlation = new AtomicReference<CorrelationData>();
        doAnswer(invocation -> {
            correlation.set(invocation.getArgument(3));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        publisher.publishOnce();
        correlation.get().getFuture().complete(new CorrelationData.Confirm(true, null));
        assertThat(db.status(id)).isEqualTo("PENDING");
    }

    @Test
    void gaugesRefreshAfterFailureAndSuccessfulRetry() {
        String id = db.addEvent(1, now.minusSeconds(20));
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(false, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        publisher.publishOnce();
        assertThat(registry.get("classroom_outbox_pending").tag("instance_id", "app-a").gauge().value()).isEqualTo(1);
        assertThat(registry.get("classroom_outbox_oldest_age_seconds").tag("instance_id", "app-a").gauge().value())
                .isBetween(19.0, 30.0);
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        db.makeDue(id);
        publisher.publishOnce();
        assertThat(registry.get("classroom_outbox_pending").tag("instance_id", "app-a").gauge().value()).isZero();
        assertThat(registry.get("classroom_outbox_oldest_age_seconds").gauge().value()).isZero();
    }

    @Test
    void backoffUsesTheFirstAttemptAndCapsAtThirtySeconds() {
        var policy = new OutboxBackoffPolicy();
        assertThat(policy.delaySeconds(1)).isEqualTo(1);
        assertThat(policy.delaySeconds(2)).isEqualTo(2);
        assertThat(policy.delaySeconds(3)).isEqualTo(5);
        assertThat(policy.delaySeconds(4)).isEqualTo(10);
        assertThat(policy.delaySeconds(5)).isEqualTo(30);
        assertThat(policy.delaySeconds(Integer.MAX_VALUE)).isEqualTo(30);
    }
}
