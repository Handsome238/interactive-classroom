package edu.classroom.knowledge;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 知识点只属于创建它的教师；同一教师名称唯一由 uq_knowledge_name 仲裁。 */
@Repository
public class KnowledgePointRepository {
    private final JdbcTemplate jdbc;

    public KnowledgePointRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public List<KnowledgeModels.Point> byOwner(String ownerId) {
        return jdbc.query("""
            SELECT knowledge_point_id, name, description FROM knowledge_point
            WHERE owner_id=? ORDER BY name, knowledge_point_id
            """, (row, index) -> new KnowledgeModels.Point(UUID.fromString(row.getString(1)), row.getString(2), row.getString(3)),
            ownerId);
    }

    public boolean exists(String ownerId, String name) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_point WHERE owner_id=? AND name=?",
            Integer.class, ownerId, name);
        return count != null && count > 0;
    }

    public void insert(UUID knowledgePointId, String ownerId, String name, String description) {
        jdbc.update("INSERT INTO knowledge_point(knowledge_point_id,owner_id,name,description) VALUES(?,?,?,?)",
            knowledgePointId.toString(), ownerId, name, description);
    }
}
