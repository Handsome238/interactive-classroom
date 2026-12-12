package edu.classroom.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.classroom.RoomPresence;
import edu.classroom.identity.SessionUser;
import edu.classroom.observability.ObservabilityModels.Observability;
import edu.classroom.observability.ObservabilityModels.TelemetryInput;
import edu.classroom.observability.ObservabilityModels.TelemetryKind;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** API-46/47：只读演示看板与客户端观测上报。两者都不修改课堂业务状态，也不写入持久化事件。 */
@Service
public class ObservabilityService {
    private final ObservabilityRepository repository;
    private final RoomAccess access;
    private final RoomPresence presence;
    private final InstanceRegistry instances;
    private final MetricWindowStore windows;
    private final IdempotencyExecutor idempotency;
    private final ObjectMapper mapper;
    private final Clock clock;

    public ObservabilityService(ObservabilityRepository repository, RoomAccess access, RoomPresence presence,
                                InstanceRegistry instances, MetricWindowStore windows,
                                IdempotencyExecutor idempotency, ObjectMapper mapper, Clock clock) {
        this.repository = repository;
        this.access = access;
        this.presence = presence;
        this.instances = instances;
        this.windows = windows;
        this.idempotency = idempotency;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** 同一一致性读事务内读取上界、待发事件与成员名单，避免各字段来自不同时刻的课堂状态。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Observability snapshot(UUID roomId, SessionUser user) {
        access.requireTeacher(roomId, user);
        var observedAt = clock.instant();
        var outbox = repository.outbox(roomId);
        var members = repository.joinedUserIds(roomId);
        int online = (int) presence.online(roomId, members, observedAt).values().stream()
                .filter(Boolean::booleanValue).count();
        return new Observability(roomId, instances.healthyCount(), online, outbox.pending(), outbox.oldestAgeMs(),
                repository.lastCommittedSeq(roomId),
                windows.snapshot(roomId, TelemetryKind.ANSWER_RENDER),
                windows.snapshot(roomId, TelemetryKind.HAND_RENDER),
                windows.snapshot(roomId, TelemetryKind.RECOVERY),
                observedAt);
    }

    /**
     * 观测样本按幂等键去重：同一键的重复上报返回原结果且不再计入窗口，
     * 避免客户端重试把一次测量变成两条样本。样本不进入 room_event。
     */
    @Transactional
    public IdempotencyExecutor.Result telemetry(UUID roomId, SessionUser user, UUID key, TelemetryInput input) {
        access.requireMember(roomId, user, true);
        var userId = UUID.fromString(user.userId());
        String path = "/api/v1/rooms/" + roomId + "/telemetry";
        return idempotency.execute(userId, "POST", path, key, mapper.valueToTree(input), () -> {
            windows.record(roomId, input.kind(), input.durationMs(), input.clockMode());
            return mapper.createObjectNode();
        });
    }
}
