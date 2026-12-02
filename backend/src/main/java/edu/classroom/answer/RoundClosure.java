package edu.classroom.answer;

import edu.classroom.shared.event.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** A 结束课堂时调用；保留冻结名单和已提交答案，截止不等于公布。 */
@Service
public class RoundClosure {
    private final JdbcTemplate jdbc;
    private final EventAppender events;
    public RoundClosure(JdbcTemplate jdbc, EventAppender events) { this.jdbc = jdbc; this.events = events; }

    @Transactional(propagation=Propagation.MANDATORY)
    public void closeForRoomEnd(UUID roomId, Instant now) {
        var open = jdbc.query("SELECT round_id,version FROM question_round WHERE room_id=? AND state='OPEN' FOR UPDATE",
            (r,n) -> Map.entry(r.getString("round_id"), r.getInt("version")), roomId.toString());
        for (var round : open) {
            jdbc.update("UPDATE question_round SET state='CLOSED',version=version+1,closed_at=? WHERE round_id=?", Timestamp.from(now), round.getKey());
            events.append(roomId, EventType.ROUND_CLOSED, Map.of("roundId", round.getKey(), "version", round.getValue() + 1, "closedAt", now));
        }
    }
}
