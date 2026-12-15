package edu.classroom.question;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.shared.api.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static edu.classroom.question.QuestionModels.*;

/** question 是题头（owner、最新版本号、归档标记），question_version 是不可变内容。 */
@Repository
public class QuestionRepository {
    private static final TypeReference<List<Option>> OPTIONS = new TypeReference<>() {};
    private static final TypeReference<List<String>> IDS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final PageCursor cursors;
    private final ObjectMapper mapper;

    public QuestionRepository(JdbcTemplate jdbc, PageCursor cursors, ObjectMapper mapper) {
        this.jdbc = jdbc; this.cursors = cursors; this.mapper = mapper;
    }

    public Instant now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", (r, n) -> r.getTimestamp(1).toInstant());
    }

    public boolean exists(UUID questionId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM question WHERE question_id=?", Integer.class, questionId.toString());
        return count != null && count > 0;
    }

    public String owner(UUID questionId) {
        return jdbc.query("SELECT owner_id FROM question WHERE question_id=?", (r, n) -> r.getString(1), questionId.toString())
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    public int latestVersion(UUID questionId) {
        return jdbc.query("SELECT latest_version FROM question WHERE question_id=?", (r, n) -> r.getInt(1), questionId.toString())
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    public boolean archived(UUID questionId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT archived FROM question WHERE question_id=?",
                (r, n) -> r.getBoolean(1), questionId.toString()).stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND)));
    }

    public boolean knowledgePointOwned(UUID knowledgePointId, String ownerId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_point WHERE knowledge_point_id=? AND owner_id=?",
                Integer.class, knowledgePointId.toString(), ownerId);
        return count != null && count > 0;
    }

    /** 建轮次时校验的题目版本最小信息；题目或版本不存在时返回空。 */
    public record VersionRef(String ownerId, boolean archived, String knowledgePointId, List<Option> options) {}

    public java.util.Optional<VersionRef> versionRef(UUID questionId, int version) {
        return jdbc.query("""
                SELECT q.owner_id,q.archived,v.options_json,v.knowledge_point_id
                FROM question q JOIN question_version v ON v.question_id=q.question_id AND v.version=?
                WHERE q.question_id=?
                """, (r, n) -> new VersionRef(r.getString("owner_id"), r.getBoolean("archived"),
                        r.getString("knowledge_point_id"), json(r.getString("options_json"), OPTIONS)),
                version, questionId.toString()).stream().findFirst();
    }

    /** 版本内容；version 为空时读取最新版本。 */
    public Question find(UUID questionId, Integer version) {
        Integer selected = version == null ? latestVersion(questionId) : version;
        return jdbc.query("""
                SELECT q.question_id,q.latest_version,q.archived,v.version,v.question_type,v.stem,v.options_json,
                       v.correct_option_ids,v.explanation,v.knowledge_point_id,v.created_at AS version_created_at
                FROM question q JOIN question_version v ON v.question_id=q.question_id AND v.version=?
                WHERE q.question_id=?
                """, this::question, selected, questionId.toString())
                .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    public Page<Question> list(String ownerId, String cursor, int limit, UUID knowledgePointId, boolean archived) {
        String scope = "questions:" + ownerId + ":" + archived + ":" + (knowledgePointId == null ? "ALL" : knowledgePointId);
        var position = cursors.decode(cursor, scope);
        var args = new ArrayList<Object>();
        StringBuilder sql = new StringBuilder("""
                SELECT q.question_id,q.latest_version,q.archived,v.version,v.question_type,v.stem,v.options_json,
                       v.correct_option_ids,v.explanation,v.knowledge_point_id,v.created_at AS version_created_at
                FROM question q JOIN question_version v ON v.question_id=q.question_id AND v.version=q.latest_version
                WHERE q.owner_id=? AND q.archived=?
                """);
        args.add(ownerId); args.add(archived);
        if (knowledgePointId != null) { sql.append(" AND v.knowledge_point_id=?"); args.add(knowledgePointId.toString()); }
        if (position != null) {
            sql.append(" AND (q.created_at<? OR (q.created_at=? AND q.question_id<?))");
            args.add(Timestamp.from(position.at())); args.add(Timestamp.from(position.at())); args.add(position.id().toString());
        }
        sql.append(" ORDER BY q.created_at DESC,q.question_id DESC LIMIT ?"); args.add(limit + 1);
        var rows = jdbc.query(sql.toString(), this::question, args.toArray());
        boolean more = rows.size() > limit;
        var items = rows.stream().limit(limit).toList();
        var last = items.isEmpty() ? null : items.get(items.size() - 1);
        return new Page<>(items, more ? cursors.encode(scope, last.createdAt(), last.questionId()) : null);
    }

    /** 题头与第一个版本一次写入；调用方已校验教师对知识点的归属。 */
    public void create(UUID questionId, String ownerId, Write input, List<String> correct, Instant now) {
        jdbc.update("INSERT INTO question(question_id,owner_id,latest_version,archived,created_at) VALUES(?,?,1,FALSE,?)",
                questionId.toString(), ownerId, Timestamp.from(now));
        insertVersion(questionId, 1, input, correct, now);
    }

    /** 修订：先以 latest_version 做乐观锁推进题头，再写不可变版本；两者在同一事务。 */
    public void revise(UUID questionId, int expectedVersion, Write input, List<String> correct, Instant now) {
        int updated = jdbc.update("UPDATE question SET latest_version=? WHERE question_id=? AND latest_version=?",
                expectedVersion + 1, questionId.toString(), expectedVersion);
        if (updated == 0) throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        insertVersion(questionId, expectedVersion + 1, input, correct, now);
    }

    public void archive(UUID questionId) {
        jdbc.update("UPDATE question SET archived=TRUE WHERE question_id=?", questionId.toString());
    }

    private void insertVersion(UUID questionId, int version, Write input, List<String> correct, Instant now) {
        jdbc.update("""
                INSERT INTO question_version(question_id,version,knowledge_point_id,question_type,stem,options_json,
                    correct_option_ids,explanation,created_at) VALUES(?,?,?,?,?,?,?,?,?)
                """, questionId.toString(), version, input.knowledgePointId().toString(), input.type().name(), input.stem(),
                json(input.options()), json(correct), input.explanation(), Timestamp.from(now));
    }

    private Question question(ResultSet row, int index) throws SQLException {
        var type = Type.valueOf(row.getString("question_type"));
        var write = new Write(type, row.getString("stem"), json(row.getString("options_json"), OPTIONS),
                json(row.getString("correct_option_ids"), IDS), row.getString("explanation"),
                UUID.fromString(row.getString("knowledge_point_id")));
        return new Question(UUID.fromString(row.getString("question_id")), row.getInt("version"), row.getBoolean("archived"),
                write, row.getTimestamp("version_created_at").toInstant());
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private <T> T json(String value, TypeReference<T> type) {
        try { return mapper.readValue(value, type); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("Invalid stored question JSON", e); }
    }
}
