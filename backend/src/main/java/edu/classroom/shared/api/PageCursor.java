package edu.classroom.shared.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 游标只决定翻页位置，数据权限始终由查询的用户/课堂条件决定。 */
@Component
public class PageCursor {
    public record Position(String scope, Instant at, UUID id) {}
    private final ObjectMapper mapper;

    public PageCursor(ObjectMapper mapper) { this.mapper = mapper; }

    public Position decode(String value, String scope) {
        if (value == null) return null;
        if (value.isEmpty() || value.length() > 1000) throw invalid();
        try {
            var position = mapper.readValue(Base64.getUrlDecoder().decode(value), Position.class);
            if (position == null || !scope.equals(position.scope()) || position.at() == null || position.id() == null
                    || position.at().isBefore(Instant.EPOCH) || position.at().isAfter(Instant.parse("9999-12-31T23:59:59Z"))) {
                throw invalid();
            }
            return position;
        } catch (Exception e) { throw invalid(); }
    }

    public String encode(String scope, Instant at, UUID id) {
        try { return Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(new Position(scope, at, id))); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private BusinessException invalid() { return new BusinessException(ErrorCode.VALIDATION_FAILED); }
}
