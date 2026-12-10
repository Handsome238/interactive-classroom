package edu.classroom.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.identity.SessionUser;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** API-05/06：教师维护自己的知识点目录。创建与幂等结果在同一事务提交。 */
@Service
public class KnowledgePointService {
    static final String PATH = "/api/v1/knowledge-points";

    private final KnowledgePointRepository points;
    private final IdempotencyExecutor idempotency;
    private final ObjectMapper mapper;

    public KnowledgePointService(KnowledgePointRepository points, IdempotencyExecutor idempotency, ObjectMapper mapper) {
        this.points = points;
        this.idempotency = idempotency;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public KnowledgeModels.Points list(SessionUser teacher) {
        requireTeacher(teacher);
        return new KnowledgeModels.Points(points.byOwner(teacher.userId()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IdempotencyExecutor.Result create(SessionUser teacher, UUID key, KnowledgeModels.Input input) {
        requireTeacher(teacher);
        String description = input.description() == null ? "" : input.description();
        return idempotency.execute(UUID.fromString(teacher.userId()), "POST", PATH, key, mapper.valueToTree(input), () -> {
            // 同键重放已在 execute 内返回原结果；这一分支只处理新的逻辑创建。
            if (points.exists(teacher.userId(), input.name())) throw new BusinessException(ErrorCode.KNOWLEDGE_DUPLICATE);
            UUID id = UUID.randomUUID();
            try {
                points.insert(id, teacher.userId(), input.name(), description);
            } catch (DuplicateKeyException race) {
                // 两个实例同时创建同名知识点时由唯一索引而不是先查后插决定结果。
                throw new BusinessException(ErrorCode.KNOWLEDGE_DUPLICATE);
            }
            return new KnowledgeModels.Point(id, input.name(), description);
        });
    }

    private void requireTeacher(SessionUser user) {
        if (!user.role().equals("TEACHER")) throw new BusinessException(ErrorCode.FORBIDDEN);
    }
}
