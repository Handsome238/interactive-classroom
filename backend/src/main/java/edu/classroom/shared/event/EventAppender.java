package edu.classroom.shared.event;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.shared.api.RequestIds;
import java.util.UUID;
import java.util.function.LongFunction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
@Component
public class EventAppender {
    public record Receipt(UUID eventId,String roomSeq) {}
    private final JdbcTemplate jdbc;private final ObjectMapper mapper;
    public EventAppender(JdbcTemplate jdbc,ObjectMapper mapper) { this.jdbc=jdbc;this.mapper=mapper; }
    /** 必须在业务事务持有 classroom_writer 行锁后调用。事件与 Outbox 随业务一起提交。 */
    @Transactional(propagation=Propagation.MANDATORY)
    public Receipt append(UUID roomId,EventType type,Object payload) {
        return appendSequenced(roomId,type,seq->payload);
    }
    /** 为业务记录和事件载荷提供同一个课堂序号，构造载荷失败时随事务回滚。 */
    @Transactional(propagation=Propagation.MANDATORY)
    public Receipt appendSequenced(UUID roomId,EventType type,LongFunction<?> payload) {
        String room=roomId.toString();
        Long current=jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=? FOR UPDATE",Long.class,room);
        long seq=Math.addExact(current,1);String eventId=UUID.randomUUID().toString();
        jdbc.update("UPDATE classroom_writer SET last_seq=? WHERE room_id=?",seq,room);
        try {
            jdbc.update("INSERT INTO room_event(event_id,room_id,room_seq,event_type,payload,schema_version,occurred_at,trace_id) VALUES(?,?,?,?,?,1,CURRENT_TIMESTAMP(3),?)",
                eventId,room,seq,type.name(),mapper.writeValueAsString(payload.apply(seq)),RequestIds.current());
            jdbc.update("INSERT INTO outbox(event_id,status,attempts,next_attempt_at) VALUES(?,'PENDING',0,CURRENT_TIMESTAMP(3))",eventId);
        } catch(JsonProcessingException e) { throw new IllegalArgumentException("Event payload must be serializable",e); }
        return new Receipt(UUID.fromString(eventId),Long.toString(seq));
    }
}
