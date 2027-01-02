package edu.classroom.realtime.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.realtime.domain.EventProjectionContext.CallParticipants;
import edu.classroom.realtime.domain.RoomEvent;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import edu.classroom.shared.event.EventType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RoomEventRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public RoomEventRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public RoomHead head(UUID roomId) {
        return jdbc.query("""
            SELECT c.owner_id, w.last_seq FROM classroom c JOIN classroom_writer w ON w.room_id = c.room_id
            WHERE c.room_id = ?
            """, (rs, row) -> new RoomHead(rs.getString("owner_id"), rs.getLong("last_seq")), roomId.toString())
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
    }

    /** 实时订阅单次快照读：合并成员权限、写序号上界与最早保留序号，减少高频推送时的数据库往返。 */
    public SubscriptionState subscriptionState(UUID roomId, String userId) {
        return jdbc.query("""
            SELECT c.owner_id, m.state, w.last_seq,
                   (SELECT MIN(e.room_seq) FROM room_event e WHERE e.room_id = c.room_id) AS first_seq
            FROM classroom c
            JOIN classroom_writer w ON w.room_id = c.room_id
            LEFT JOIN membership m ON m.room_id = c.room_id AND m.user_id = ?
            WHERE c.room_id = ?
            """, (rs, row) -> {
                Object first = rs.getObject("first_seq");
                return new SubscriptionState(rs.getString("owner_id"), rs.getString("state"),
                        rs.getLong("last_seq"), first == null ? null : ((Number) first).longValue());
            }, userId, roomId.toString())
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
    }

    public Long earliestAvailable(UUID roomId) {
        return jdbc.queryForObject("SELECT MIN(room_seq) FROM room_event WHERE room_id = ?", Long.class, roomId.toString());
    }

    /** 首条保留事件之前的序号可以作为补齐起点。若历史已全部裁剪，只能从最新快照续接。 */
    public long oldestCursor(UUID roomId, long lastSeq) {
        if (lastSeq == 0) return 0;
        Long first = earliestAvailable(roomId);
        return first == null ? lastSeq : first - 1;
    }

    public List<RoomEvent> scan(UUID roomId, long afterSeq, long headSeq, int limit) {
        return jdbc.query("""
            SELECT event_id, room_id, room_seq, event_type, occurred_at, schema_version, payload
            FROM room_event WHERE room_id = ? AND room_seq > ? AND room_seq <= ? ORDER BY room_seq ASC LIMIT ?
            """, (rs, row) -> new RoomEvent(rs.getString("event_id"), rs.getString("room_id"), rs.getLong("room_seq"),
                EventType.valueOf(rs.getString("event_type")), rs.getTimestamp("occurred_at").toInstant(),
                rs.getInt("schema_version"), json(rs.getString("payload"))), roomId.toString(), afterSeq, headSeq, limit);
    }

    /** 网关内部控制事件先于成员鉴权与出站投影处理，不向客户端暴露原始载荷。 */
    public List<RoomEvent> membershipChanges(UUID roomId, long afterSeq, long headSeq, int limit) {
        return jdbc.query("""
            SELECT event_id, room_id, room_seq, event_type, occurred_at, schema_version, payload
            FROM room_event WHERE room_id = ? AND room_seq > ? AND room_seq <= ?
                AND event_type IN ('MEMBER_KICKED', 'MEMBER_LEFT') ORDER BY room_seq ASC LIMIT ?
            """, (rs, row) -> new RoomEvent(rs.getString("event_id"), rs.getString("room_id"), rs.getLong("room_seq"),
                EventType.valueOf(rs.getString("event_type")), rs.getTimestamp("occurred_at").toInstant(),
                rs.getInt("schema_version"), json(rs.getString("payload"))), roomId.toString(), afterSeq, headSeq, limit);
    }

    public String membershipState(UUID roomId, String userId) {
        return jdbc.query("SELECT state FROM membership WHERE room_id = ? AND user_id = ?",
                (rs, row) -> rs.getString(1), roomId.toString(), userId).stream().findFirst().orElse(null);
    }

    public Map<String, Long> revealedAtSequences(UUID roomId, long headSeq) {
        var revealed = new HashMap<String, Long>();
        jdbc.query("""
            SELECT room_seq, payload FROM room_event
            WHERE room_id = ? AND event_type = 'ROUND_REVEALED' AND room_seq <= ? ORDER BY room_seq
            """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                String roundId = json(rs.getString("payload")).path("roundId").asText();
                revealed.merge(roundId, rs.getLong("room_seq"), Math::min);
            }, roomId.toString(), headSeq);
        return revealed;
    }

    public Map<String, List<String>> optionOrders(Set<String> roundIds, String userId) {
        if (roundIds.isEmpty()) {
            return Map.of();
        }
        var args = new ArrayList<Object>();
        args.add(userId);
        args.addAll(roundIds);
        var orders = new HashMap<String, List<String>>();
        String placeholders = String.join(",", Collections.nCopies(roundIds.size(), "?"));
        jdbc.query("SELECT round_id, option_order FROM round_eligibility WHERE user_id = ? AND round_id IN (" + placeholders + ")",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    var order = new ArrayList<String>();
                    json(rs.getString("option_order")).forEach(option -> order.add(option.asText()));
                    orders.put(rs.getString("round_id"), List.copyOf(order));
                }, args.toArray());
        return orders;
    }

    public Map<String, CallParticipants> callParticipants(UUID roomId, long headSeq) {
        var calls = new HashMap<String, CallParticipants>();
        jdbc.query("SELECT call_id, teacher_id, student_id FROM voice_call WHERE room_id = ?",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> calls.put(rs.getString("call_id"),
                        new CallParticipants(rs.getString("teacher_id"), rs.getString("student_id"))), roomId.toString());
        jdbc.query("""
            SELECT payload FROM room_event WHERE room_id = ? AND event_type = 'CALL_CHANGED'
                AND room_seq <= ? ORDER BY room_seq
            """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                JsonNode call = json(rs.getString("payload")).path("call");
                calls.putIfAbsent(call.path("callId").asText(),
                        new CallParticipants(call.path("teacherId").asText(), call.path("studentId").asText()));
            }, roomId.toString(), headSeq);
        return calls;
    }

    private JsonNode json(String value) {
        try {
            return mapper.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid stored event JSON");
        }
    }

    public record RoomHead(String ownerId, long lastSeq) {
    }

    public record SubscriptionState(String ownerId, String memberState, long lastSeq, Long firstSeq) {
    }
}
