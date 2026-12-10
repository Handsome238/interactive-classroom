package edu.classroom.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.shared.event.EventAppender;
import edu.classroom.shared.event.EventType;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * G 模块的测试夹具：B 的题库/轮次/答案接口尚未实现，这里按契约直接写真实表，
 * 并用 EventAppender 追加真实事件，让诊断与回放读到与生产相同的数据形状。
 */
final class ReplayFixtures {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    private final ClassroomWriter writer;
    private final EventAppender events;

    ReplayFixtures(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager transactions,
                   ClassroomWriter writer, EventAppender events) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(transactions);
        this.writer = writer;
        this.events = events;
    }

    String knowledgePoint(String ownerId, String name) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO knowledge_point(knowledge_point_id,owner_id,name,description) VALUES(?,?,?,?)",
            id, ownerId, name, "测试知识点");
        return id;
    }

    /** 单选题：选项 a、b，正确集合为 a。createdAt 用固定时刻保证推荐顺序可核对。 */
    String question(String ownerId, String knowledgePointId, String stem, String createdAt) {
        String questionId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO question(question_id,owner_id,latest_version,created_at) VALUES(?,?,1,?)",
            questionId, ownerId, Timestamp.valueOf(createdAt));
        jdbc.update("""
            INSERT INTO question_version(question_id,version,knowledge_point_id,question_type,stem,options_json,correct_option_ids,explanation)
            VALUES(?,1,?,'SINGLE',?,?,?,?)
            """, questionId, knowledgePointId, stem,
            "[{\"optionId\":\"a\",\"text\":\"正确项\"},{\"optionId\":\"b\",\"text\":\"错误项\"}]", "[\"a\"]", "只有A正确");
        return questionId;
    }

    void archive(String questionId) {
        jdbc.update("UPDATE question SET archived=TRUE WHERE question_id=?", questionId);
    }

    /** 建 DRAFT 轮次并冻结作答名单；选项顺序固定为 b、a，便于核对个人顺序。 */
    String round(String roomId, String questionId, List<String> eligibleUserIds, String sourceRoundId) {
        String roundId = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO question_round(round_id,room_id,question_id,question_version,state,version,duration_seconds,shuffle_options,
                source_round_id,eligible_count)
            VALUES(?,?,?,1,'DRAFT',1,60,TRUE,?,?)
            """, roundId, roomId, questionId, sourceRoundId, eligibleUserIds.size());
        for (String userId : eligibleUserIds) {
            jdbc.update("INSERT INTO round_eligibility(round_id,user_id,option_order) VALUES(?,?,?)", roundId, userId, "[\"b\",\"a\"]");
        }
        return roundId;
    }

    void open(String roomId, String roundId) {
        transactions.executeWithoutResult(status -> {
            writer.lock(UUID.fromString(roomId));
            Instant openedAt = now();
            jdbc.update("UPDATE question_round SET state='OPEN',version=2,opened_at=?,deadline_at=? WHERE round_id=?",
                Timestamp.from(openedAt), Timestamp.from(openedAt.plusSeconds(60)), roundId);
            events.append(UUID.fromString(roomId), EventType.ROUND_OPENED, Map.of("round", roundPayload(roundId)));
        });
    }

    void close(String roomId, String roundId) {
        transactions.executeWithoutResult(status -> {
            writer.lock(UUID.fromString(roomId));
            int version = nextVersion(roundId);
            Instant closedAt = now();
            jdbc.update("UPDATE question_round SET state='CLOSED',version=?,closed_at=? WHERE round_id=?",
                version, Timestamp.from(closedAt), roundId);
            events.append(UUID.fromString(roomId), EventType.ROUND_CLOSED,
                Map.of("roundId", roundId, "version", version, "closedAt", closedAt.toString()));
        });
    }

    void reveal(String roomId, String roundId) {
        transactions.executeWithoutResult(status -> {
            writer.lock(UUID.fromString(roomId));
            int version = nextVersion(roundId);
            jdbc.update("UPDATE question_round SET state='REVEALED',version=?,revealed_at=CURRENT_TIMESTAMP(3) WHERE round_id=?",
                version, roundId);
            events.append(UUID.fromString(roomId), EventType.ROUND_REVEALED,
                Map.of("roundId", roundId, "version", version, "solution", solutionPayload(roundId)));
        });
    }

    /** 写入一条正式答案及其事件；room_seq 与事件序号一致。 */
    void answer(String roomId, String roundId, String userId, List<String> selected, boolean correct) {
        transactions.executeWithoutResult(status -> {
            writer.lock(UUID.fromString(roomId));
            long seq = jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=?", Long.class, roomId) + 1;
            String answerId = UUID.randomUUID().toString();
            Instant acceptedAt = now();
            jdbc.update("""
                INSERT INTO answer(answer_id,room_id,round_id,user_id,selected_option_ids,is_correct,accepted_at,room_seq)
                VALUES(?,?,?,?,?,?,?,?)
                """, answerId, roomId, roundId, userId, json(selected), correct, Timestamp.from(acceptedAt), seq);
            var receipt = events.append(UUID.fromString(roomId), EventType.ANSWER_ACCEPTED, Map.of(
                "userId", userId,
                "answer", Map.of("answerId", answerId, "roundId", roundId, "selectedOptionIds", selected,
                    "acceptedAt", acceptedAt.toString(), "roomSeq", Long.toString(seq), "isCorrect", correct)));
            if (!receipt.roomSeq().equals(Long.toString(seq))) throw new IllegalStateException("Answer event sequence mismatch");
        });
    }

    String hand(String roomId, String userId, long queueSeq) {
        String handId = UUID.randomUUID().toString();
        Instant raisedAt = now();
        jdbc.update("INSERT INTO hand_raise(hand_id,room_id,user_id,state,queue_seq,raised_at) VALUES(?,?,?,'WAITING',?,?)",
            handId, roomId, userId, queueSeq, Timestamp.from(raisedAt));
        transactions.executeWithoutResult(status -> {
            writer.lock(UUID.fromString(roomId));
            events.append(UUID.fromString(roomId), EventType.HAND_RAISED, Map.of("hand", Map.of(
                "handId", handId, "userId", userId, "displayName", "示例学生", "state", "WAITING",
                "raisedAt", raisedAt.toString(), "queueSeq", Long.toString(queueSeq))));
        });
        return handId;
    }

    private int nextVersion(String roundId) {
        return jdbc.queryForObject("SELECT version FROM question_round WHERE round_id=?", Integer.class, roundId) + 1;
    }

    private Instant now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", (row, index) -> row.getTimestamp(1).toInstant());
    }

    private Map<String, Object> roundPayload(String roundId) {
        return jdbc.queryForObject("""
            SELECT r.round_id,r.room_id,r.question_id,r.question_version,r.state,r.version,r.duration_seconds,r.eligible_count,
                   r.opened_at,r.deadline_at,r.source_round_id,v.question_type,v.stem,v.options_json,v.correct_option_ids,
                   v.explanation,v.knowledge_point_id
            FROM question_round r JOIN question_version v ON v.question_id=r.question_id AND v.version=r.question_version
            WHERE r.round_id=?
            """, (row, index) -> {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("roundId", row.getString("round_id"));
                payload.put("roomId", row.getString("room_id"));
                payload.put("questionId", row.getString("question_id"));
                payload.put("questionVersion", row.getInt("question_version"));
                payload.put("state", row.getString("state"));
                payload.put("version", row.getInt("version"));
                payload.put("type", row.getString("question_type"));
                payload.put("stem", row.getString("stem"));
                payload.put("options", node(row.getString("options_json")));
                payload.put("knowledgePointId", row.getString("knowledge_point_id"));
                payload.put("durationSeconds", row.getInt("duration_seconds"));
                payload.put("openedAt", row.getTimestamp("opened_at").toInstant().toString());
                payload.put("deadlineAt", row.getTimestamp("deadline_at").toInstant().toString());
                payload.put("eligibleCount", row.getInt("eligible_count"));
                payload.put("eligible", false);
                payload.put("solution", Map.of("correctOptionIds", node(row.getString("correct_option_ids")),
                    "explanation", row.getString("explanation")));
                payload.put("sourceRoundId", row.getString("source_round_id"));
                return payload;
            }, roundId);
    }

    private Map<String, Object> solutionPayload(String roundId) {
        return jdbc.queryForObject("""
            SELECT v.correct_option_ids,v.explanation FROM question_round r
            JOIN question_version v ON v.question_id=r.question_id AND v.version=r.question_version WHERE r.round_id=?
            """, (row, index) -> Map.of("correctOptionIds", node(row.getString(1)), "explanation", row.getString(2)), roundId);
    }

    private JsonNode node(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
