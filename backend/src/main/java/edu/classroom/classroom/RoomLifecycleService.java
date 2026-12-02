package edu.classroom.classroom;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.answer.RoundClosure;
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
public class RoomLifecycleService {
    private final JdbcTemplate jdbc;
    private final RoomRepository rooms;
    private final RoomAccess access;
    private final ClassroomWriter writer;
    private final IdempotencyExecutor idempotency;
    private final EventAppender events;
    private final RoundClosure rounds;
    private final InteractionCleanup interactions;
    private final ObjectMapper mapper;
    public RoomLifecycleService(JdbcTemplate jdbc, RoomRepository rooms, RoomAccess access, ClassroomWriter writer,
            IdempotencyExecutor idempotency, EventAppender events, RoundClosure rounds, InteractionCleanup interactions, ObjectMapper mapper) {
        this.jdbc = jdbc; this.rooms = rooms; this.access = access; this.writer = writer; this.idempotency = idempotency;
        this.events = events; this.rounds = rounds; this.interactions = interactions; this.mapper = mapper;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result start(UUID roomId, SessionUser user, UUID key, Version input) {
        return change(roomId, user, key, input, false);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result end(UUID roomId, SessionUser user, UUID key, Version input) {
        return change(roomId, user, key, input, true);
    }

    private IdempotencyExecutor.Result change(UUID roomId, SessionUser user, UUID key, Version input, boolean ending) {
        access.requireTeacher(roomId, user);
        var now = writer.lock(roomId); access.requireTeacher(roomId, user);
        String path = "/api/v1/rooms/" + roomId + (ending ? "/end" : "/start");
        return idempotency.execute(UUID.fromString(user.userId()), "POST", path, key, mapper.valueToTree(input), () -> {
            var room = rooms.find(roomId);
            RoomService.checkVersion(room, input.expectedVersion());
            if (room.state() != (ending ? State.RUNNING : State.CREATED)) throw new BusinessException(ErrorCode.ROOM_STATE_INVALID);
            if (ending) {
                rounds.closeForRoomEnd(roomId, now);
                interactions.forRoom(roomId);
                jdbc.update("UPDATE classroom SET state='ENDED',version=version+1,ended_at=? WHERE room_id=?", Timestamp.from(now), roomId.toString());
            } else jdbc.update("UPDATE classroom SET state='RUNNING',version=version+1 WHERE room_id=?", roomId.toString());
            var changed = rooms.find(roomId);
            events.append(roomId, ending ? EventType.ROOM_ENDED : EventType.ROOM_STARTED, Map.of("room", changed));
            return changed;
        });
    }
}
