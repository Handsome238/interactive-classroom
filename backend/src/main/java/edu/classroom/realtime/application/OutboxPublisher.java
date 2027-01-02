package edu.classroom.realtime.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.infrastructure.messaging.MessagingConfiguration;
import edu.classroom.realtime.domain.OutboxBackoffPolicy;
import edu.classroom.realtime.domain.OutboxMetricsSnapshot;
import edu.classroom.realtime.persistence.OutboxRepository;
import edu.classroom.realtime.persistence.OutboxRepository.ClaimedEvent;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "app.realtime", name = "outbox-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxPublisher.class);
    private final OutboxRepository repository;
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final RealtimeProperties properties;
    private final String instanceId;
    private final Clock clock;
    private final Duration confirmTimeout;
    private final OutboxBackoffPolicy backoff = new OutboxBackoffPolicy();
    private final AtomicReference<OutboxMetricsSnapshot> metrics =
            new AtomicReference<>(new OutboxMetricsSnapshot(0, 0));
    private long lastMetricsRefreshMillis = Long.MIN_VALUE;

    @Autowired
    public OutboxPublisher(OutboxRepository repository, RabbitTemplate rabbit, ObjectMapper mapper,
                           MeterRegistry registry, RealtimeProperties properties,
                           @Value("${app.instance-id}") String instanceId) {
        this(repository, rabbit, mapper, registry, properties, instanceId, Clock.systemUTC(), Duration.ofSeconds(5));
    }

    OutboxPublisher(OutboxRepository repository, RabbitTemplate rabbit, ObjectMapper mapper,
                    MeterRegistry registry, RealtimeProperties properties, String instanceId,
                    Clock clock, Duration confirmTimeout) {
        this.repository = repository;
        this.rabbit = rabbit;
        this.mapper = mapper;
        this.properties = properties;
        this.instanceId = instanceId;
        this.clock = clock;
        this.confirmTimeout = confirmTimeout;
        rabbit.setMandatory(true);
        Gauge.builder("classroom_outbox_pending", metrics, ref -> ref.get().pendingAndClaimed())
                .tag("instance_id", instanceId).register(registry);
        Gauge.builder("classroom_outbox_oldest_age_seconds", metrics, ref -> ref.get().oldestPendingAgeSeconds())
                .tag("instance_id", instanceId).register(registry);
    }

    @Scheduled(fixedDelayString = "${app.realtime.outbox-poll-ms:50}", scheduler = "realtimeTaskScheduler")
    public void publishOnce() {
        boolean active = false;
        try {
            var events = repository.claimBatch(instanceId, properties.getOutboxBatchSize(), properties.getOutboxLeaseSeconds());
            active = !events.isEmpty();
            // 整批先发送，再等待各自 confirm，避免逐条超时耗尽后续记录的租约。
            var confirmed = new java.util.ArrayList<ClaimedEvent>();
            var publications = events.stream()
                    .map(event -> new PendingPublication(event, send(event))).toList();
            for (var publication : publications) {
                var event = publication.event();
                String errorCode = awaitConfirm(publication.result());
                if (errorCode == null) {
                    confirmed.add(event);
                } else {
                    int attempts = event.attempts() + 1;
                    repository.markFailed(event, attempts, clock.instant().plusSeconds(backoff.delaySeconds(attempts)), errorCode);
                    LOG.warn("Outbox notification publish failed: code={}", errorCode);
                }
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
            }
            repository.markConfirmed(confirmed);
        } finally {
            long now = clock.millis();
            if (active || lastMetricsRefreshMillis == Long.MIN_VALUE
                    || metrics.get().pendingAndClaimed() > 0 || now - lastMetricsRefreshMillis >= 500) {
                metrics.set(repository.metricsSnapshot());
                lastMetricsRefreshMillis = now;
            }
        }
    }

    private CompletableFuture<String> send(ClaimedEvent event) {
        try {
            var notification = event.notification();
            var messageProperties = new MessageProperties();
            messageProperties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            messageProperties.setMessageId(notification.eventId());
            messageProperties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            var message = new Message(mapper.writeValueAsBytes(notification), messageProperties);
            var correlation = new CorrelationData();
            rabbit.send(MessagingConfiguration.EVENTS, "room." + notification.roomId(), message, correlation);
            return correlation.getFuture().<String>handle((confirm, failure) -> {
                if (failure != null) {
                    return "PUBLISH_ERROR";
                }
                if (correlation.getReturned() != null) {
                    return "UNROUTABLE";
                }
                return confirm.isAck() ? null : "BROKER_NACK";
            }).completeOnTimeout("CONFIRM_TIMEOUT", confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return CompletableFuture.completedFuture("PUBLISH_ERROR");
        }
    }

    private String awaitConfirm(CompletableFuture<String> result) {
        try {
            return result.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "INTERRUPTED";
        } catch (ExecutionException e) {
            return "PUBLISH_ERROR";
        }
    }

    private record PendingPublication(ClaimedEvent event, CompletableFuture<String> result) {
    }
}
