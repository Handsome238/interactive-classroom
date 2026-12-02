package edu.classroom.classroom;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.identity.SessionUser;
import edu.classroom.interaction.InteractionCleanup;
import edu.classroom.shared.api.*;
import edu.classroom.shared.event.*;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import static edu.classroom.classroom.RoomModels.*;

@Service
public class MembershipService {
    private final JdbcTemplate jdbc;
    private final RoomRepository rooms;
    private final MemberRepository members;
    private final RoomAccess access;
    private final ClassroomWriter writer;
    private final IdempotencyExecutor idempotency;
    private final EventAppender events;
    private final InteractionCleanup cleanup;
    private final ObjectMapper mapper;
    public MembershipService(JdbcTemplate jdbc, RoomRepository rooms, MemberRepository members, RoomAccess access,
            ClassroomWriter writer, IdempotencyExecutor idempotency, EventAppender events, InteractionCleanup cleanup, ObjectMapper mapper) {
        this.jdbc = jdbc; this.rooms = rooms; this.members = members; this.access = access; this.writer = writer;
        this.idempotency = idempotency; this.events = events; this.cleanup = cleanup; this.mapper = mapper;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result join(SessionUser user, UUID key, Join input) {
        if (!user.role().equals("STUDENT")) throw new BusinessException(ErrorCode.FORBIDDEN);
        UUID userId = UUID.fromString(user.userId());
        var original = idempotency.findCompleted(userId, "POST", "/api/v1/memberships", key);
        UUID roomId = original.map(data -> UUID.fromString(data.at("/room/roomId").asText())).orElseGet(() -> resolve(input.joinCode()));
        var now = writer.lock(roomId);
        var room = rooms.find(roomId);
        String state = members.state(roomId, user.userId());
        if ("KICKED".equals(state)) throw new BusinessException(ErrorCode.MEMBER_KICKED);
        var result = idempotency.execute(userId, "POST", "/api/v1/memberships", key, mapper.valueToTree(input), () -> {
            if (room.state() == State.ENDED) throw new BusinessException(ErrorCode.ROOM_ENDED);
            if (!"JOINED".equals(state)) {
                if (rooms.joinedCount(roomId) >= room.capacity()) throw new BusinessException(ErrorCode.ROOM_FULL);
                if (state == null) jdbc.update("INSERT INTO membership(room_id,user_id,state,joined_at) VALUES(?,?,'JOINED',?)", roomId.toString(), user.userId(), Timestamp.from(now));
                else jdbc.update("UPDATE membership SET state='JOINED' WHERE room_id=? AND user_id=?", roomId.toString(), user.userId());
                // 首次加入/重入后还未建立实时订阅；事件不读取临时 Redis 状态，避免把网络等待带入写锁。
                var member = new Member(user, "JOINED", false, now,
                    jdbc.queryForObject("SELECT joined_at FROM membership WHERE room_id=? AND user_id=?", (r,n) -> r.getTimestamp(1).toInstant(), roomId.toString(), user.userId()));
                events.append(roomId, EventType.MEMBER_JOINED, Map.of("member", member));
                return new Membership(room.forUser(user), member);
            }
            return new Membership(room.forUser(user), members.find(roomId, user.userId(), now));
        });
        // findCompleted 与取得幂等行锁之间，另一个实例可能已提交原加入操作；加入码也可能已被复用。
        // 对最终重放结果的真实课堂再鉴权，不能用新课堂的加入权限读取旧课堂的成功结果。
        if (result.replayed()) {
            UUID replayRoom = UUID.fromString(result.data().at("/room/roomId").asText());
            if ("KICKED".equals(members.state(replayRoom, user.userId()))) throw new BusinessException(ErrorCode.MEMBER_KICKED);
            access.requireMember(replayRoom, user, true);
        }
        return result;
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Page<Member> list(UUID roomId, SessionUser user, String cursor, int limit) {
        access.requireTeacher(roomId, user);
        return members.list(roomId, cursor, limit, rooms.now());
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result leave(UUID roomId, SessionUser user, UUID key) {
        if (!user.role().equals("STUDENT")) throw new BusinessException(ErrorCode.FORBIDDEN);
        access.requireMember(roomId, user, true);
        writer.lock(roomId); access.requireMember(roomId, user, true);
        return idempotency.execute(UUID.fromString(user.userId()), "POST", "/api/v1/rooms/" + roomId + "/leave", key, mapper.createObjectNode(), () -> {
            if ("JOINED".equals(members.state(roomId, user.userId()))) {
                cleanup.forMember(roomId, user.userId());
                jdbc.update("UPDATE membership SET state='LEFT' WHERE room_id=? AND user_id=?", roomId.toString(), user.userId());
                events.append(roomId, EventType.MEMBER_LEFT, Map.of("userId", user.userId()));
            }
            return Map.of();
        });
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result kick(UUID roomId, UUID targetId, SessionUser user, UUID key, Kick input) {
        access.requireTeacher(roomId, user);
        writer.lock(roomId); access.requireTeacher(roomId, user);
        return idempotency.execute(UUID.fromString(user.userId()), "POST", "/api/v1/rooms/" + roomId + "/members/" + targetId + "/kick", key, mapper.valueToTree(input), () -> {
            String state = members.state(roomId, targetId.toString());
            if (state == null || state.equals("KICKED")) throw new BusinessException(ErrorCode.MEMBER_NOT_FOUND);
            cleanup.forMember(roomId, targetId.toString());
            jdbc.update("UPDATE membership SET state='KICKED' WHERE room_id=? AND user_id=?", roomId.toString(), targetId.toString());
            events.append(roomId, EventType.MEMBER_KICKED, Map.of("userId", targetId.toString(), "reason", input.reason()));
            return Map.of();
        });
    }

    private UUID resolve(String code) {
        var active = jdbc.query("SELECT room_id FROM classroom WHERE active_join_code=?", (r,n) -> r.getString(1), code);
        if (!active.isEmpty()) return UUID.fromString(active.get(0));
        return jdbc.query("SELECT room_id FROM classroom WHERE join_code=? ORDER BY created_at DESC,room_id DESC LIMIT 1", (r,n) -> r.getString(1), code)
            .stream().findFirst().map(UUID::fromString).orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
    }
}
