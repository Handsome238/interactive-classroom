package edu.classroom.question;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.identity.SessionUser;
import edu.classroom.shared.api.*;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import static edu.classroom.question.QuestionModels.*;

/** 题库写服务：题目版本不可变，修订生成 version+1，历史轮次继续引用原版本。 */
@Service
public class QuestionService {
    private final QuestionRepository questions;
    private final IdempotencyExecutor idempotency;
    private final ObjectMapper mapper;

    public QuestionService(QuestionRepository questions, IdempotencyExecutor idempotency, ObjectMapper mapper) {
        this.questions = questions; this.idempotency = idempotency; this.mapper = mapper;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result create(SessionUser user, UUID key, Write input) {
        requireTeacher(user);
        var correct = QuestionRules.normalize(input);
        return idempotency.execute(UUID.fromString(user.userId()), "POST", "/api/v1/questions", key,
                mapper.valueToTree(input), () -> {
                    // 校验放在幂等回调内：同键重放直接返回原结果，不因知识点后来的变化改判失败。
                    requireKnowledgePoint(input.knowledgePointId(), user);
                    UUID questionId = UUID.randomUUID();
                    questions.create(questionId, user.userId(), input, correct, questions.now());
                    return questions.find(questionId, 1);
                });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Question get(UUID questionId, SessionUser user, Integer version) {
        requireTeacher(user);
        requireOwner(questionId, user);
        return questions.find(questionId, version);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<Question> list(SessionUser user, String cursor, int limit, UUID knowledgePointId, boolean archived) {
        requireTeacher(user);
        return questions.list(user.userId(), cursor, limit, knowledgePointId, archived);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result update(UUID questionId, SessionUser user, UUID key, Update input) {
        requireTeacher(user);
        requireOwner(questionId, user);
        var correct = QuestionRules.normalize(input.question());
        return idempotency.execute(UUID.fromString(user.userId()), "PUT", "/api/v1/questions/" + questionId, key,
                mapper.valueToTree(input), () -> {
                    requireOwner(questionId, user);
                    int latest = questions.latestVersion(questionId);
                    if (latest != input.expectedVersion()) throw new BusinessException(ErrorCode.VERSION_CONFLICT);
                    requireKnowledgePoint(input.question().knowledgePointId(), user);
                    questions.revise(questionId, latest, input.question(), correct, questions.now());
                    return questions.find(questionId, latest + 1);
                });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result archive(UUID questionId, SessionUser user, UUID key, Version input) {
        requireTeacher(user);
        requireOwner(questionId, user);
        return idempotency.execute(UUID.fromString(user.userId()), "POST", "/api/v1/questions/" + questionId + "/archive",
                key, mapper.valueToTree(input), () -> {
                    requireOwner(questionId, user);
                    if (questions.latestVersion(questionId) != input.expectedVersion())
                        throw new BusinessException(ErrorCode.VERSION_CONFLICT);
                    if (!questions.archived(questionId)) questions.archive(questionId);
                    return questions.find(questionId, null);
                });
    }

    private static void requireTeacher(SessionUser user) {
        if (!user.role().equals("TEACHER")) throw new BusinessException(ErrorCode.FORBIDDEN);
    }

    /** 题目存在但属于其他教师时返回 404，避免泄露他人在题库中的存在性。 */
    private void requireOwner(UUID questionId, SessionUser user) {
        if (!questions.exists(questionId)) throw new BusinessException(ErrorCode.NOT_FOUND);
        if (!questions.owner(questionId).equals(user.userId())) throw new BusinessException(ErrorCode.NOT_FOUND);
    }

    /** 知识点必须存在且属于当前教师；不存在与不归属都返回 404。 */
    private void requireKnowledgePoint(UUID knowledgePointId, SessionUser user) {
        if (!questions.knowledgePointOwned(knowledgePointId, user.userId())) throw new BusinessException(ErrorCode.NOT_FOUND);
    }
}

