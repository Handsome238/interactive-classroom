package edu.classroom.shared.api;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PageCursorTest {
    private final PageCursor cursors = new PageCursor(JsonMapper.builder().findAndAddModules().build());

    @Test void cursorPreservesTiedTimestampAndResourceId() {
        var id = UUID.randomUUID();
        var at = Instant.parse("2026-12-03T00:00:00.123Z");
        var encoded = cursors.encode("rooms:teacher:RUNNING", at, id);
        assertThat(cursors.decode(encoded, "rooms:teacher:RUNNING")).isEqualTo(new PageCursor.Position("rooms:teacher:RUNNING", at, id));
    }

    @Test void malformedAndCrossUserCursorsAreRejected() {
        var encoded = cursors.encode("members:room-1", Instant.now(), UUID.randomUUID());
        for (String cursor : new String[]{"", "!bad!", "a".repeat(1001), encoded}) {
            assertThatThrownBy(() -> cursors.decode(cursor, "members:room-2"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        }
        assertThat(cursors.decode(null, "rooms")).isNull();
    }
}
