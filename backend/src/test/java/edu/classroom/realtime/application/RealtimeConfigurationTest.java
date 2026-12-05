package edu.classroom.realtime.application;

import edu.classroom.realtime.api.RoomEventRabbitListener;
import edu.classroom.realtime.api.RtcRabbitListener;
import edu.classroom.realtime.api.PresenceRabbitListener;
import edu.classroom.infrastructure.messaging.MessagingConfiguration;
import edu.classroom.realtime.domain.OutboxMetricsSnapshot;
import edu.classroom.realtime.domain.OutboxNotification;
import edu.classroom.realtime.persistence.OutboxRepository;
import edu.classroom.realtime.persistence.RoomSequenceRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class RealtimeConfigurationTest {
    @Test
    void unavailableRabbitDoesNotPreventStartupPublishingRetryOrPromptShutdown() throws Exception {
        int unavailablePort;
        try (var socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            unavailablePort = socket.getLocalPort();
        }
        var repository = mock(OutboxRepository.class);
        var notification = new OutboxNotification(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "1", 1, Instant.now(), UUID.randomUUID().toString());
        var claim = new OutboxRepository.ClaimedEvent(notification, 0, "app-no-mq", Instant.now().plusSeconds(60));
        when(repository.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(List.of(claim));
        when(repository.isLeaseActive(claim)).thenReturn(true);
        when(repository.metricsSnapshot()).thenReturn(new OutboxMetricsSnapshot(1, 1));
        assertTimeout(Duration.ofSeconds(10), () -> new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration.class))
                .withUserConfiguration(RealtimeSchedulingConfiguration.class, MessagingConfiguration.class,
                        RoomWakeupDispatcher.class, RoomEventRabbitListener.class, RtcRabbitListener.class, PresenceRabbitListener.class,
                        PresenceMessagingConfiguration.class, OutboxPublisher.class)
                .withBean(OutboxRepository.class, () -> repository)
                .withBean(RtcSignalingRelay.class, () -> mock(RtcSignalingRelay.class))
                .withBean(PresenceNotifier.class, () -> mock(PresenceNotifier.class))
                .withBean(ObjectMapper.class, () -> new ObjectMapper().findAndRegisterModules())
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues("app.instance-id=app-no-mq", "app.realtime.reconciler-enabled=false",
                        "app.realtime.heartbeat-check-enabled=false", "app.realtime.outbox-poll-ms=60000",
                        "spring.rabbitmq.host=127.0.0.1", "spring.rabbitmq.port=" + unavailablePort,
                        "spring.rabbitmq.connection-timeout=100ms", "spring.rabbitmq.publisher-confirm-type=correlated",
                        "spring.rabbitmq.publisher-returns=true", "spring.rabbitmq.listener.simple.acknowledge-mode=manual",
                        "spring.rabbitmq.listener.simple.prefetch=100")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var registry = context.getBean(RabbitListenerEndpointRegistry.class);
                    assertThat(registry.getListenerContainers()).hasSize(3).allSatisfy(container -> {
                        assertThat(container.isRunning()).isTrue();
                        assertThat(((org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer) container)
                                .getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
                    });
                    assertTimeout(Duration.ofSeconds(2), () -> context.getBean(OutboxPublisher.class).publishOnce());
                    verify(repository, atLeastOnce()).markFailed(eq(claim), eq(1), any(Instant.class), eq("PUBLISH_ERROR"));
                    assertTimeout(Duration.ofSeconds(3), context::close);
                    assertThat(registry.getListenerContainers()).allMatch(container -> !container.isRunning());
                }));
    }

    @Test
    void disablingAllWorkersCreatesNoSchedulerRabbitListenerOrDatabaseQueries() {
        var jdbc = mock(JdbcTemplate.class);
        new ApplicationContextRunner()
                .withUserConfiguration(RealtimeSchedulingConfiguration.class, OutboxPublisher.class,
                        MissingEventReconciler.class, RoomEventRabbitListener.class, OutboxRepository.class,
                        RoomSequenceRepository.class, RoomWakeupDispatcher.class, RtcRabbitListener.class, PresenceRabbitListener.class)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withPropertyValues("app.realtime.outbox-enabled=false", "app.realtime.rabbit-listener-enabled=false",
                        "app.realtime.reconciler-enabled=false", "app.realtime.heartbeat-check-enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(RealtimeProperties.class)
                            .doesNotHaveBean(OutboxPublisher.class).doesNotHaveBean(RoomEventRabbitListener.class)
                            .doesNotHaveBean(RtcRabbitListener.class).doesNotHaveBean(PresenceRabbitListener.class)
                            .doesNotHaveBean(MissingEventReconciler.class).doesNotHaveBean(ThreadPoolTaskScheduler.class)
                            .doesNotHaveBean("org.springframework.context.annotation.internalScheduledAnnotationProcessor");
                    var properties = context.getBean(RealtimeProperties.class);
                    assertThat(properties.isOutboxEnabled()).isFalse();
                    assertThat(properties.isRabbitListenerEnabled()).isFalse();
                    assertThat(properties.isReconcilerEnabled()).isFalse();
                    verify(jdbc, atMostOnce()).afterPropertiesSet();
                    verifyNoMoreInteractions(jdbc);
                });
    }

    @Test
    void defaultsMatchTheRealtimeSchedulingContract() {
        var properties = new RealtimeProperties();
        assertThat(properties.isOutboxEnabled()).isTrue();
        assertThat(properties.isRabbitListenerEnabled()).isTrue();
        assertThat(properties.isReconcilerEnabled()).isTrue();
        assertThat(properties.getOutboxBatchSize()).isEqualTo(100);
        assertThat(properties.getOutboxLeaseSeconds()).isEqualTo(15);
        assertThat(properties.getOutboxPollMs()).isEqualTo(50);
        assertThat(properties.getReconcileMs()).isEqualTo(2000);
    }

    @Test
    void reconciliationHasItsOwnSchedulingCapacityWhilePublisherWaitsForConfirm() {
        new ApplicationContextRunner().withUserConfiguration(RealtimeSchedulingConfiguration.class)
                .withPropertyValues("app.realtime.outbox-enabled=false", "app.realtime.reconciler-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasBean("realtimeTaskScheduler");
                    var scheduler = context.getBean("realtimeTaskScheduler", ThreadPoolTaskScheduler.class);
                    assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(2);
                });
    }

    @Test
    void presenceTopologyUsesRabbitMq4CompatibleDurableDeclarations() {
        var config = new PresenceMessagingConfiguration();
        var declarables = config.presenceTopology("app-a");
        var exchanges = declarables.getDeclarablesByType(FanoutExchange.class);
        var queues = declarables.getDeclarablesByType(Queue.class);
        var bindings = declarables.getDeclarablesByType(Binding.class);
        assertThat(exchanges).singleElement().satisfies(exchange -> {
            assertThat(exchange.getName()).isEqualTo(PresenceMessagingConfiguration.EXCHANGE);
            assertThat(exchange.isDurable()).isTrue();
            assertThat(exchange.isAutoDelete()).isFalse();
        });
        assertThat(queues).singleElement().satisfies(queue -> {
            assertThat(queue.getName()).isEqualTo("classroom.presence.app-a");
            assertThat(queue.isDurable()).isTrue();
            assertThat(queue.isExclusive()).isFalse();
            assertThat(queue.isAutoDelete()).isFalse();
            assertThat(queue.getArguments()).containsEntry("x-message-ttl", 15_000);
        });
        assertThat(bindings).singleElement().satisfies(binding -> {
            assertThat(binding.getExchange()).isEqualTo(PresenceMessagingConfiguration.EXCHANGE);
            assertThat(binding.getDestination()).isEqualTo("classroom.presence.app-a");
        });
        assertThatThrownBy(() -> config.presenceTopology("bad.instance"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
