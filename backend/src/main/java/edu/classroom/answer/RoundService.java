package edu.classroom.answer;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.classroom.RoomModels;
import edu.classroom.classroom.RoomRepository;
import edu.classroom.answer.RoundRepository.Row;
import edu.classroom.identity.SessionUser;
import edu.classroom.question.QuestionRepository;
import edu.classroom.question.RoundViews;
import edu.classroom.shared.api.*;
import edu.classroom.shared.event.*;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import static edu.classroom.answer.RoundModels.*;

/**
 * 轮次状态机：DRAFT → OPEN → CLOSED → REVEALED。
 * 开题在同一事务内冻结名单、题目版本、截止时间与选项顺序，并追加 ROUND_OPENED；
 * A 的恢复快照按最后一条 ROUND_OPENED 的序号回表读取轮次，因此事件与轮次行必须同时可见。
 */
@Service
public class RoundService {
    private final RoundRepository rounds;
    private final QuestionRepository questions;
    private final RoomRepository rooms;
    private final RoomAccess access;
    private final ClassroomWriter writer;
    private final IdempotencyExecutor idempotency;
    private final EventAppender events;
    private final OptionOrder optionOrder;
    private final ObjectMapper mapper;

    public RoundService(RoundRepository rounds, QuestionRepository questions, RoomRepository rooms, RoomAccess access,
                        ClassroomWriter writer, IdempotencyExecutor idempotency, EventAppender events,
                        OptionOrder optionOrder, ObjectMapper mapper) {
        this.rounds = rounds; this.questions = questions; this.rooms = rooms; this.access = access; this.writer = writer;
        this.idempotency = idempotency; this.events = events; this.optionOrder = optionOrder; this.mapper = mapper;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result create(UUID roomId, SessionUser user, UUID key, Create input) {
        access.requireTeacher(roomId, user);
        var now = writer.lock(roomId);
        access.requireTeacher(roomId, user);
        // 校验放在幂等回调内：同键重放直接返回原结果，不因题目后来被归档等原因改判失败。
        return idempotency.execute(UUID.fromString(user.userId()), "POST", "/api/v1/rooms/" + roomId + "/rounds", key,
                mapper.valueToTree(input), () -> {
                    if (rooms.find(roomId).state() == RoomModels.State.ENDED)
                        throw new BusinessException(ErrorCode.ROOM_ENDED);
                    var version = version(user, input.questionId(), input.questionVersion());
                    Row source = input.sourceRoundId() == null ? null : retestSource(roomId, input);
                    if (source != null && !source.knowledgePointId().equals(version.knowledgePointId()))
                        throw new BusinessException(ErrorCode.RETEST_INVALID);
                    if (source != null && source.questionId().equals(input.questionId().toString()))
                        throw new BusinessException(ErrorCode.RETEST_INVALID);

                    UUID roundId = UUID.randomUUID();
                    rounds.create(roundId, roomId, input.questionId(), input.questionVersion(), input.durationSeconds(),
                            input.shuffleOptions(), input.sourceRoundId(), now);
                    var row = rounds.find(roomId, roundId);
                    var view = row.view(List.of(), false, true);
                    events.append(roomId, EventType.ROUND_CREATED, Map.of("round", view));
                    return view;
                });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result open(UUID roomId, UUID roundId, SessionUser user, UUID key, Version input) {
        access.requireTeacher(roomId, user);
        var now = writer.lock(roomId);
        access.requireTeacher(roomId, user);
        return idempotency.execute(UUID.fromString(user.userId()), "POST",
                "/api/v1/rooms/" + roomId + "/rounds/" + roundId + "/open", key, mapper.valueToTree(input), () -> {
                    var row = rounds.lock(roomId, roundId);
                    checkVersion(row, input);
                    if ("OPEN".equals(row.state())) throw new BusinessException(ErrorCode.ROUND_ALREADY_OPEN);
                    if (!"DRAFT".equals(row.state())) throw new BusinessException(ErrorCode.ROUND_STATE_INVALID);
                    if (rooms.find(roomId).state() != RoomModels.State.RUNNING)
                        throw new BusinessException(ErrorCode.ROOM_STATE_INVALID);
                    if (rounds.otherOpenRound(roomId, roundId)) throw new BusinessException(ErrorCode.ROUND_ALREADY_OPEN);

                    var students = rounds.eligibleStudentIds(roomId);
                    var optionIds = row.options().stream().map(RoundViews.Option::optionId).toList();
                    var orders = new java.util.LinkedHashMap<String, List<String>>();
                    for (String studentId : students) {
                        orders.put(studentId, optionOrder.order(optionIds, studentId, roundId.toString(), row.shuffleOptions()));
                    }
                    rounds.freezeAll(roundId, orders);
                    Instant deadline = now.plusSeconds(row.durationSeconds());
                    rounds.open(roundId, now, deadline, students.size());

                    var opened = rounds.find(roomId, roundId);
                    var view = opened.view(List.of(), false, true);
                    events.append(roomId, EventType.ROUND_OPENED, Map.of("round", view));
                    return view;
                });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result close(UUID roomId, UUID roundId, SessionUser user, UUID key, Version input) {
        access.requireTeacher(roomId, user);
        var now = writer.lock(roomId);
        access.requireTeacher(roomId, user);
        return idempotency.execute(UUID.fromString(user.userId()), "POST",
                "/api/v1/rooms/" + roomId + "/rounds/" + roundId + "/close", key, mapper.valueToTree(input), () -> {
                    var row = rounds.lock(roomId, roundId);
                    checkVersion(row, input);
                    if (!"OPEN".equals(row.state())) throw new BusinessException(ErrorCode.ROUND_STATE_INVALID);
                    rounds.close(roundId, now);
                    var closed = rounds.find(roomId, roundId);
                    events.append(roomId, EventType.ROUND_CLOSED,
                            Map.of("roundId", roundId.toString(), "version", closed.version(), "closedAt", now));
                    return closed.view(List.of(), false, true);
                });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result reveal(UUID roomId, UUID roundId, SessionUser user, UUID key, Version input) {
        access.requireTeacher(roomId, user);
        var now = writer.lock(roomId);
        access.requireTeacher(roomId, user);
        return idempotency.execute(UUID.fromString(user.userId()), "POST",
                "/api/v1/rooms/" + roomId + "/rounds/" + roundId + "/reveal", key, mapper.valueToTree(input), () -> {
                    var row = rounds.lock(roomId, roundId);
                    checkVersion(row, input);
                    // 结课只把 OPEN 置 CLOSED，课堂结束后仍允许公布已截止的题目。
                    if (!"CLOSED".equals(row.state())) throw new BusinessException(ErrorCode.ROUND_STATE_INVALID);
                    rounds.reveal(roundId, now);
                    var revealed = rounds.find(roomId, roundId);
                    events.append(roomId, EventType.ROUND_REVEALED,
                            Map.of("roundId", roundId.toString(), "version", revealed.version(), "solution", revealed.solution()));
                    return revealed.view(List.of(), false, true);
                });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<RoundViews.Round> list(UUID roomId, SessionUser user, String cursor, int limit) {
        access.requireMember(roomId, user, true);
        boolean teacher = isTeacher(roomId, user);
        var page = rounds.list(roomId, cursor, limit, teacher);
        var ids = page.items().stream().map(Row::roundId).toList();
        var orders = teacher ? Map.<String, List<String>>of() : rounds.optionOrders(roomId, ids, user.userId());
        var items = page.items().stream()
                .map(row -> row.view(orders.get(row.roundId()), orders.containsKey(row.roundId()), teacher || row.revealed()))
                .toList();
        return new Page<>(items, page.nextCursor());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RoundViews.Round get(UUID roomId, UUID roundId, SessionUser user) {
        access.requireMember(roomId, user, true);
        boolean teacher = isTeacher(roomId, user);
        var row = rounds.find(roomId, roundId);
        if (!teacher && "DRAFT".equals(row.state())) throw new BusinessException(ErrorCode.NOT_FOUND);
        var order = teacher ? null : rounds.optionOrder(roundId, user.userId());
        return row.view(order, order != null, teacher || row.revealed());
    }

    /**
     * 自动截止：按到期轮次逐课堂取得写锁后重查再转 CLOSED。
     * 与人工 close 共用同一状态判断，两个实例并发触发时只有第一次转换生效。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int autoClose(UUID roomId) {
        var now = writer.lock(roomId);
        int closed = 0;
        for (var row : rounds.dueRounds(roomId)) {
            rounds.close(UUID.fromString(row.roundId()), now);
            events.append(roomId, EventType.ROUND_CLOSED,
                    Map.of("roundId", row.roundId(), "version", row.version() + 1, "closedAt", now));
            closed++;
        }
        return closed;
    }

    private boolean isTeacher(UUID roomId, SessionUser user) {
        return user.role().equals("TEACHER") && rooms.find(roomId).ownerId().toString().equals(user.userId());
    }

    private static void checkVersion(Row row, Version input) {
        if (row.version() != input.expectedVersion()) throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }

    /** 题目必须属于当前教师、未归档且版本存在，否则统一按题目版本不可用处理。 */
    private QuestionRepository.VersionRef version(SessionUser user, UUID questionId, int questionVersion) {
        var ref = questions.versionRef(questionId, questionVersion)
                .filter(value -> value.ownerId().equals(user.userId()))
                .filter(value -> !value.archived())
                .orElseThrow(() -> new BusinessException(ErrorCode.QUESTION_VERSION_NOT_FOUND));
        return ref;
    }

    /** 二次测验的原轮次：属于本课堂、已公布，且必须是不同题目。 */
    private Row retestSource(UUID roomId, Create input) {
        var row = rounds.maybeFind(roomId, input.sourceRoundId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RETEST_INVALID));
        if (!row.revealed()) throw new BusinessException(ErrorCode.RETEST_INVALID);
        return row;
    }
}


