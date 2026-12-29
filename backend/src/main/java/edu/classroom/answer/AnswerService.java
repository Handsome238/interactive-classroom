package edu.classroom.answer;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.application.RateLimitService;
import edu.classroom.realtime.domain.RateLimitScenario;
import edu.classroom.shared.api.*;
import edu.classroom.shared.event.*;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import static edu.classroom.answer.AnswerModels.*;

/**
 * 正式作答：先查已有答案，再判截止与资格，最后在业务事务里写答案、写事件与 Outbox。
 * 顺序不能调换——先判截止会把"响应丢失后的重试"误判为 ROUND_CLOSED，学生的答案就落在成功与失败之间。
 */
@Service
public class AnswerService {
    private final AnswerRepository answers;
    private final RoundRepository rounds;
    private final RoomAccess access;
    private final ClassroomWriter writer;
    private final IdempotencyExecutor idempotency;
    private final EventAppender events;
    private final ObjectMapper mapper;
    private final RateLimitService rateLimits;

    public AnswerService(AnswerRepository answers, RoundRepository rounds, RoomAccess access, ClassroomWriter writer,
                         IdempotencyExecutor idempotency, EventAppender events, ObjectMapper mapper, RateLimitService rateLimits) {
        this.answers = answers; this.rounds = rounds; this.access = access; this.writer = writer;
        this.rateLimits = rateLimits;
        this.idempotency = idempotency; this.events = events; this.mapper = mapper;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Submitted submit(UUID roomId, UUID roundId, SessionUser user, UUID key, Submit input) {
        access.requireMember(roomId, user, false);
        var now = writer.lock(roomId);
        access.requireMember(roomId, user, false);
        var selected = normalize(input.selectedOptionIds());
        boolean[] logical = {false};
        var result = idempotency.execute(UUID.fromString(user.userId()), "POST",
                "/api/v1/rooms/" + roomId + "/rounds/" + roundId + "/answers", key, mapper.valueToTree(new Submit(selected)), () -> {
                    var row = rounds.lock(roomId, roundId);
                    if (!rounds.eligible(roundId, user.userId())) throw new BusinessException(ErrorCode.NOT_ELIGIBLE);

                    var existing = answers.find(roomId, roundId, user.userId());
                    if (existing != null) {
                        // 相同选项的重复请求返回原回执，即使本轮已经截止；不同选项才是改答冲突。
                        if (existing.selected().equals(selected)) {
                            logical[0] = true;
                            // 逻辑重复按当前可见性返回判分：已公布时学生能看到结果，未公布时仍为 null。
                            return AnswerRepository.view(existing, row.revealed() ? existing.correct() : null);
                        }
                        throw new BusinessException(ErrorCode.ANSWER_ALREADY_SUBMITTED);
                    }
                    // 同键重放和已落库的逻辑重复都已返回，只有新作答尝试占用配额。
                    rateLimits.acquire(RateLimitScenario.ANSWER_SUBMIT, user.userId());
                    if (!"OPEN".equals(row.state()) || row.deadlineAt() == null || !now.isBefore(row.deadlineAt()))
                        throw new BusinessException(ErrorCode.ROUND_CLOSED);
                    validate(selected, row);

                    boolean correct = Grading.correct(selected, row.correctOptionIds());
                    String answerId = UUID.randomUUID().toString();
                    // 事件载荷给教师真实判分结果；C 的出站投影在学生侧按公布序号把 isCorrect 置为 null。
                    // appendSequenced 把同一个课堂序号交给载荷构造函数，答案 room_seq 与事件序号因此必然一致。
                    var receipt = events.appendSequenced(roomId, EventType.ANSWER_ACCEPTED, seq -> Map.of(
                            "userId", user.userId(), "answer", new Answer(UUID.fromString(answerId), roundId, selected, now,
                                    Long.toString(seq), correct)));
                    var stored = new AnswerRepository.Stored(answerId, roomId.toString(), roundId.toString(),
                            user.userId(), selected, correct, now, Long.parseLong(receipt.roomSeq()));
                    answers.insert(stored);
                    // 学生侧提交成功时答案尚未公布，回执里的 isCorrect 必须是 null。
                    return AnswerRepository.view(stored, null);
                });
        return new Submitted(result, logical[0]);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MaybeAnswer me(UUID roomId, UUID roundId, SessionUser user) {
        access.requireMember(roomId, user, true);
        var row = rounds.find(roomId, roundId);
        var stored = answers.find(roomId, roundId, user.userId());
        if (stored == null) return new MaybeAnswer(null);
        return new MaybeAnswer(AnswerRepository.view(stored, row.revealed() ? stored.correct() : null));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<AnswerRecord> page(UUID roomId, UUID roundId, SessionUser user, String cursor, int limit) {
        access.requireTeacher(roomId, user);
        rounds.find(roomId, roundId);
        return answers.page(roomId, roundId, cursor, limit);
    }

    /** 集合语义：去重校验后按字典序规范化，保证同一逻辑答案在不同请求中哈希一致。 */
    static List<String> normalize(List<String> selected) {
        if (new HashSet<>(selected).size() != selected.size()) throw new BusinessException(ErrorCode.VALIDATION_FAILED);
        return selected.stream().sorted().toList();
    }

    /** 选项必须属于本轮冻结的题目版本；单选与判断必须恰好一项。 */
    static void validate(List<String> selected, RoundRepository.Row row) {
        var allowed = new HashSet<String>();
        row.options().forEach(option -> allowed.add(option.optionId()));
        if (!allowed.containsAll(selected)) throw new BusinessException(ErrorCode.OPTION_INVALID);
        if (!"MULTIPLE".equals(row.type()) && selected.size() != 1)
            throw new BusinessException(ErrorCode.OPTION_INVALID);
    }
}

