package edu.classroom.knowledge;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

/** 知识点与题库标签的 HTTP 模型；字段与 OpenAPI 的 KnowledgePoint/KnowledgePointInput 一致。 */
public final class KnowledgeModels {
    private KnowledgeModels() {}

    public record Input(@NotBlank @Size(max = 80) String name, @Size(max = 500) String description) {}

    public record Point(UUID knowledgePointId, String name, String description) {}

    public record Points(List<Point> items) {}
}
