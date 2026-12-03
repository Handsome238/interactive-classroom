package edu.classroom.realtime.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.domain.EventProjectionContext;
import edu.classroom.realtime.domain.EventProjectionContext.CallParticipants;
import edu.classroom.realtime.domain.RoomEvent;
import edu.classroom.shared.event.EventType;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.*;

class EventVisibilityProjectorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final EventVisibilityProjector projector = new EventVisibilityProjector();
    private final SessionUser owner = new SessionUser("owner", "教师", "TEACHER");
    private final SessionUser student = new SessionUser("student", "学生", "STUDENT");
    private final SessionUser other = new SessionUser("other", "其他学生", "STUDENT");
    private final EventProjectionContext context = new EventProjectionContext(Map.of("round", 10L),
            Map.of("round", List.of("b", "a")), Map.of("call", new CallParticipants("owner", "student")));

    @ParameterizedTest
    @EnumSource(EventType.class)
    void roomOwnerSeesEveryEventAndCompletePayloadWithoutMutatingStoredEvent(EventType type) throws Exception {
        var event = event(type);
        var original = event.payload().deepCopy();
        var projected = projector.project(event, owner, "owner", context).orElseThrow();
        var expected = original.deepCopy();
        if (expected.get("round") instanceof com.fasterxml.jackson.databind.node.ObjectNode round) {
            round.put("eligible", false);
        }
        assertThat(projected.payload()).isEqualTo(expected);
        assertThat(event.payload()).isEqualTo(original);
        assertThat(projected.roomSeq()).isEqualTo("5");
        assertThat(projected.type()).isEqualTo(type);
    }

    @ParameterizedTest
    @EnumSource(EventType.class)
    void studentsSeeOnlyPublicEventsAndTheirOwnPrivateEvents(EventType type) throws Exception {
        var event = event(type);
        boolean ownVisible = type != EventType.ROUND_CREATED && type != EventType.MEMBER_KICKED;
        var publicTypes = EnumSet.of(EventType.ROOM_UPDATED, EventType.ROOM_STARTED, EventType.ROOM_ENDED,
                EventType.ROUND_OPENED, EventType.ROUND_CLOSED, EventType.ROUND_REVEALED);
        assertThat(projector.project(event, student, "owner", context).isPresent()).isEqualTo(ownVisible);
        assertThat(projector.project(event, other, "owner", context).isPresent()).isEqualTo(publicTypes.contains(type));
        var unrelatedTeacher = new SessionUser("other", "其他教师", "TEACHER");
        assertThat(projector.project(event, unrelatedTeacher, "owner", context).isPresent()).isEqualTo(publicTypes.contains(type));
    }

    @ParameterizedTest
    @EnumSource(value = EventType.class, names = {"ROOM_UPDATED", "ROOM_STARTED", "ROOM_ENDED"})
    void studentsNeverReceiveTheRoomJoinCode(EventType type) throws Exception {
        var event = event(type);
        assertThat(projector.project(event, student, "owner", context).orElseThrow().payload().at("/room/joinCode").isNull()).isTrue();
        assertThat(event.payload().at("/room/joinCode").asText()).isEqualTo("123456");
    }

    @Test
    void openingRoundRedactsSolutionAndUsesTheFrozenPersonalOptionOrder() throws Exception {
        var event = event(EventType.ROUND_OPENED);
        var projected = projector.project(event, student, "owner", context).orElseThrow().payload().path("round");
        assertThat(projected.path("solution").isNull()).isTrue();
        assertThat(projected.path("eligible").asBoolean()).isTrue();
        assertThat(projected.path("options").get(0).path("optionId").asText()).isEqualTo("b");
        assertThat(projected.path("options").get(1).path("optionId").asText()).isEqualTo("a");
        var ineligible = projector.project(event, other, "owner", EventProjectionContext.EMPTY).orElseThrow().payload().path("round");
        assertThat(ineligible.path("eligible").asBoolean()).isFalse();
        assertThat(ineligible.path("solution").isNull()).isTrue();
        var teacher = projector.project(event, owner, "owner", context).orElseThrow().payload().path("round");
        assertThat(teacher.path("solution").isObject()).isTrue();
        assertThat(teacher.path("eligible").asBoolean()).isFalse();
        assertThat(teacher.path("options").get(0).path("optionId").asText()).isEqualTo("a");
        assertThat(event.payload().at("/round/eligible").asBoolean()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"4,true", "5,true", "6,false"})
    void correctnessDependsOnRevealSequenceAtTheTimeOfTheAnswer(long revealedAt, boolean visible) throws Exception {
        var history = new EventProjectionContext(Map.of("round", revealedAt), Map.of(), Map.of());
        var projected = projector.project(event(EventType.ANSWER_ACCEPTED), student, "owner", history).orElseThrow();
        assertThat(projected.payload().at("/answer/isCorrect").isBoolean()).isEqualTo(visible);
        assertThat(projected.payload().at("/answer/isCorrect").isNull()).isEqualTo(!visible);
        assertThat(projector.project(event(EventType.ANSWER_ACCEPTED), student, "owner", EventProjectionContext.EMPTY)
                .orElseThrow().payload().at("/answer/isCorrect").isNull()).isTrue();
    }

    @Test
    void callTextWithoutKnownParticipantsIsHidden() throws Exception {
        assertThat(projector.project(event(EventType.CALL_TEXT), student, "owner", EventProjectionContext.EMPTY)).isEmpty();
    }

    private RoomEvent event(EventType type) throws Exception {
        String payload = switch (type) {
            case ROOM_UPDATED, ROOM_STARTED, ROOM_ENDED -> "{\"room\":{\"joinCode\":\"123456\"}}";
            case MEMBER_JOINED -> "{\"member\":{\"user\":{\"userId\":\"student\"}}}";
            case MEMBER_LEFT, MEMBER_KICKED, HAND_CANCELLED -> "{\"userId\":\"student\"}";
            case HAND_RAISED -> "{\"hand\":{\"userId\":\"student\"}}";
            case ROUND_CREATED, ROUND_OPENED -> """
                {"round":{"roundId":"round","eligible":true,"solution":{"correctOptionIds":["a"]},
                 "options":[{"optionId":"a","text":"A"},{"optionId":"b","text":"B"}]}}
                """;
            case ROUND_CLOSED -> "{\"roundId\":\"round\",\"version\":3,\"closedAt\":\"2026-12-03T00:00:00Z\"}";
            case ROUND_REVEALED -> "{\"roundId\":\"round\",\"solution\":{\"correctOptionIds\":[\"a\"]}}";
            case ANSWER_ACCEPTED -> "{\"userId\":\"student\",\"answer\":{\"roundId\":\"round\",\"isCorrect\":true}}";
            case CALL_CHANGED -> "{\"call\":{\"callId\":\"call\",\"teacherId\":\"owner\",\"studentId\":\"student\"}}";
            case CALL_TEXT -> "{\"message\":{\"callId\":\"call\",\"text\":\"private text\"}}";
        };
        return new RoomEvent(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 5, type,
                Instant.now(), 1, mapper.readTree(payload));
    }
}
