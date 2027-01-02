package edu.classroom.shared.transaction;
import edu.classroom.shared.api.*;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
@Component
public class ClassroomWriter {
    private final JdbcTemplate jdbc;
    public ClassroomWriter(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    /** 业务服务先开启事务，再锁课堂；所得数据库时间用于截止判断。 */
    @Transactional(propagation=Propagation.MANDATORY)
    public Instant lock(UUID roomId) {
        return lockPosition(roomId).now();
    }
    public record Position(long lastSeq, Instant now) {}
    @Transactional(propagation=Propagation.MANDATORY)
    public Position lockPosition(UUID roomId) {
        var rows=jdbc.query("SELECT last_seq FROM classroom_writer WHERE room_id=? FOR UPDATE",(r,n)->r.getLong(1),roomId.toString());
        if(rows.isEmpty()) throw new BusinessException(ErrorCode.ROOM_NOT_FOUND);
        return new Position(rows.get(0), jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)",(r,n)->r.getTimestamp(1).toInstant()));
    }
}
