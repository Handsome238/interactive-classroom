package edu.classroom.classroom;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.identity.SessionUser;
import edu.classroom.shared.api.*;
import edu.classroom.shared.event.*;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import static edu.classroom.classroom.RoomModels.*;

@Service
public class RoomService {
    private final JdbcTemplate jdbc;
    private final RoomRepository rooms;
    private final RoomAccess access;
    private final ClassroomWriter writer;
    private final IdempotencyExecutor idempotency;
    private final EventAppender events;
    private final ObjectMapper mapper;
    private final SecureRandom random = new SecureRandom();

    public RoomService(JdbcTemplate jdbc, RoomRepository rooms, RoomAccess access, ClassroomWriter writer,
                       IdempotencyExecutor idempotency, EventAppender events, ObjectMapper mapper) {
        this.jdbc = jdbc; this.rooms = rooms; this.access = access; this.writer = writer;
        this.idempotency = idempotency; this.events = events; this.mapper = mapper;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result create(SessionUser user, UUID key, Create input) {
        if (!user.role().equals("TEACHER")) throw new BusinessException(ErrorCode.FORBIDDEN);
        return idempotency.execute(UUID.fromString(user.userId()), "POST", "/api/v1/rooms", key, mapper.valueToTree(input), () -> {
            UUID id = UUID.randomUUID();
            var now = rooms.now();
            boolean inserted = false;
            for (int attempt = 0; attempt < 16; attempt++) {
                String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
                try {
                    jdbc.update("INSERT INTO classroom(room_id,owner_id,title,join_code,capacity,created_at) VALUES(?,?,?,?,?,?)",
                        id.toString(), user.userId(), input.title(), code, input.capacity(), Timestamp.from(now));
                    inserted = true; break;
                } catch (DuplicateKeyException collision) { /* 未结束课堂的唯一索引负责仲裁加入码碰撞。 */ }
            }
            if (!inserted) throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE);
            jdbc.update("INSERT INTO classroom_writer(room_id,last_seq) VALUES(?,0)", id.toString());
            var room = rooms.find(id);
            var initial = mapper.createObjectNode();
            initial.set("room", mapper.valueToTree(room));
            initial.put("throughSeq", "0");
            initial.putNull("activeRound"); initial.putNull("myAnswer"); initial.putNull("statistics");
            initial.putArray("hands"); initial.putNull("activeCall"); initial.putArray("recentMessages");
            initial.put("generatedAt", now.toString());
            jdbc.update("INSERT INTO room_snapshot(room_id,through_seq,state_json,generated_at) VALUES(?,0,?,?)",
                id.toString(), initial.toString(), Timestamp.from(now));
            return room;
        });
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Page<Room> list(SessionUser user, String cursor, int limit, State state) { return rooms.list(user, cursor, limit, state); }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Room get(UUID roomId, SessionUser user) {
        access.requireMember(roomId, user, false);
        return rooms.find(roomId).forUser(user);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result update(UUID roomId, SessionUser user, UUID key, Update input) {
        access.requireTeacher(roomId, user);
        writer.lock(roomId);
        access.requireTeacher(roomId, user);
        return idempotency.execute(UUID.fromString(user.userId()), "PATCH", "/api/v1/rooms/" + roomId, key, mapper.valueToTree(input), () -> {
            var room = rooms.find(roomId);
            checkVersion(room, input.expectedVersion());
            if (room.state() != State.CREATED || input.capacity() < rooms.joinedCount(roomId)) throw new BusinessException(ErrorCode.ROOM_STATE_INVALID);
            jdbc.update("UPDATE classroom SET title=?,capacity=?,version=version+1 WHERE room_id=?", input.title(), input.capacity(), roomId.toString());
            var updated = rooms.find(roomId);
            events.append(roomId, EventType.ROOM_UPDATED, Map.of("room", updated));
            return updated;
        });
    }

    static void checkVersion(Room room, int expected) {
        if (room.version() != expected) throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }
}
