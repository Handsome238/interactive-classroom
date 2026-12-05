package edu.classroom.realtime.application;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class PresenceMessagingConfiguration {
    public static final String EXCHANGE = "classroom.presence.v1";

    @Bean
    Declarables presenceTopology(@Value("${app.instance-id}") String instanceId) {
        if (!instanceId.matches("[a-zA-Z0-9_-]{1,64}")) { throw new IllegalArgumentException("Invalid INSTANCE_ID"); }
        var exchange = new FanoutExchange(EXCHANGE, false, false);
        var queue = QueueBuilder.nonDurable("classroom.presence." + instanceId).ttl(15_000).build();
        return new Declarables(exchange, queue, BindingBuilder.bind(queue).to(exchange));
    }
}
