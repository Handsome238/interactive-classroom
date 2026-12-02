package edu.classroom.infrastructure.messaging;
import org.springframework.amqp.core.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
@Configuration
public class MessagingConfiguration {
    public static final String EVENTS="classroom.events.v1", RTC="classroom.rtc.v1";
    @Bean Declarables classroomTopology(@Value("${app.instance-id}") String instance) {
        if(!instance.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid INSTANCE_ID");
        var events=new TopicExchange(EVENTS,true,false);var queue=new Queue("classroom.gateway."+instance,true);
        var rtc=new DirectExchange(RTC,true,false);var rtcQueue=QueueBuilder.durable("classroom.rtc."+instance).ttl(30_000).build();
        return new Declarables(events,queue,BindingBuilder.bind(queue).to(events).with("room.*"),rtc,rtcQueue,BindingBuilder.bind(rtcQueue).to(rtc).with(instance));
    }
}
