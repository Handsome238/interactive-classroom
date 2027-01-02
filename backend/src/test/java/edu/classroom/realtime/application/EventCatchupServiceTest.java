package edu.classroom.realtime.application;

import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.RealtimeDatabase;
import edu.classroom.realtime.domain.EventCatchupQuery;
import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.api.ErrorCode;
import edu.classroom.shared.event.EventType;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class EventCatchupServiceTest {
    private RealtimeDatabase db;
    private RoomEventRepository repository;
    private EventCatchupService service;
    private SimpleMeterRegistry registry;
    private SessionUser student;
    private UUID room;

    @BeforeEach
    void setUp() {
        db = new RealtimeDatabase();
        room = UUID.fromString(db.roomId);
        student = new SessionUser(UUID.randomUUID().toString(), "学生", "STUDENT");
        db.jdbc.update("INSERT INTO membership VALUES (?, ?, 'JOINED')", db.roomId, student.userId());
        repository = spy(new RoomEventRepository(db.jdbc, new ObjectMapper()));
        registry = new SimpleMeterRegistry();
        service = new EventCatchupService(new RoomAccess(db.jdbc), repository, new EventVisibilityProjector(), registry);
    }

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void sharedAnswerPageKeepsProjectionAndRevocationPerConnection() {
        var teacher = new SessionUser(db.ownerId, "教师", "TEACHER");
        for (int seq = 1; seq <= 4; seq++) {
            String user = seq == 2 ? student.userId() : UUID.randomUUID().toString();
            db.addRawEvent(seq, EventType.ANSWER_ACCEPTED, """
                    {"userId":"%s","answer":{"roundId":"r","isCorrect":true}}
                    """.formatted(user));
        }
        var query = query("0", "4", "100");
        var own = service.catchupForSubscription(room, student, query);
        assertThat(own.events()).hasSize(1);
        assertThat(own.events().get(0).payload().at("/answer/isCorrect").isNull()).isTrue();
        assertThat(own.scannedThroughSeq()).isEqualTo("4");
        var all = service.catchupForSubscription(room, teacher, query);
        assertThat(all.events()).hasSize(4);
        assertThat(all.events().get(1).payload().at("/answer/isCorrect").asBoolean()).isTrue();
        verify(repository, times(1)).scan(room, 0, 4, 100);
        db.jdbc.update("UPDATE membership SET state='KICKED' WHERE room_id=? AND user_id=?", db.roomId, student.userId());
        assertThatThrownBy(() -> service.catchupForSubscription(room, student, query))
                .isInstanceOf(edu.classroom.shared.api.BusinessException.class);
    }

    @Test
    void sharedRoomTailSupportsDifferentSubRangesAndSharedRevealLookup() {
        var other = new SessionUser(UUID.randomUUID().toString(), "另一名学生", "STUDENT");
        db.jdbc.update("INSERT INTO membership VALUES (?, ?, 'JOINED')", db.roomId, other.userId());
        db.addRawEvent(1, EventType.ROOM_STARTED, "{\"room\":{\"joinCode\":\"123456\"}}");
        db.addRawEvent(2, EventType.ANSWER_ACCEPTED, """
                {"userId":"%s","answer":{"roundId":"r1","isCorrect":true}}
                """.formatted(student.userId()));
        db.addRawEvent(3, EventType.ANSWER_ACCEPTED, """
                {"userId":"%s","answer":{"roundId":"r1","isCorrect":false}}
                """.formatted(other.userId()));
        var first = service.catchupForSubscription(room, student, query("0", "3", "100"));
        assertThat(first.events()).hasSize(2);
        assertThat(first.events().get(0).payload().at("/room/joinCode").isNull()).isTrue();
        assertThat(first.events().get(1).payload().at("/answer/isCorrect").isNull()).isTrue();
        var subRange = service.catchupForSubscription(room, other, query("1", "3", "100"));
        assertThat(subRange.events()).hasSize(1);
        assertThat(subRange.events().get(0).roomSeq()).isEqualTo("3");
        verify(repository, times(1)).scan(room, 0, 3, 100);
        verify(repository, times(1)).revealedAtSequences(room, 3);
    }

    @Test
    void emptyClassroomAllowsZeroCursorAndCountsSuccessfulCatchup() {
        var page = service.catchup(room, student, query("0", null, null));
        assertThat(page.events()).isEmpty();
        assertThat(page.scannedThroughSeq()).isEqualTo("0");
        assertThat(page.headSeq()).isEqualTo("0");
        assertThat(page.hasMore()).isFalse();
        assertThat(registry.get("classroom_event_replay_total").tag("reason", "http_catchup").counter().count()).isEqualTo(1);
    }

    @Test
    void hiddenRawEventsStillConsumeTheLimitAndAdvanceTheScanCursor() {
        db.addRawEvent(1, EventType.ROUND_CREATED, "{\"round\":{\"eligible\":false}}");
        db.addRawEvent(2, EventType.MEMBER_KICKED, "{\"userId\":\"other\"}");
        db.addRawEvent(3, EventType.ROOM_STARTED, "{\"room\":{\"joinCode\":\"123456\"}}");
        var page = service.catchup(room, student, query("0", null, "2"));
        assertThat(page.events()).isEmpty();
        assertThat(page.scannedThroughSeq()).isEqualTo("2");
        assertThat(page.headSeq()).isEqualTo("3");
        assertThat(page.hasMore()).isTrue();
        var end = service.catchup(room, student, query(page.scannedThroughSeq(), page.headSeq(), "2"));
        assertThat(end.events()).hasSize(1);
        assertThat(end.events().get(0).payload().at("/room/joinCode").isNull()).isTrue();
        assertThat(end.scannedThroughSeq()).isEqualTo("3");
        assertThat(end.hasMore()).isFalse();
        var teacher = new SessionUser(db.ownerId, "教师", "TEACHER");
        assertThat(service.catchup(room, teacher, query("0", "999999999999999999999999", "2")).events()).hasSize(2);
        var fixed = service.catchup(room, student, query("0", "1", "200"));
        assertThat(fixed.scannedThroughSeq()).isEqualTo("1");
        assertThat(fixed.headSeq()).isEqualTo("1");
        assertThat(fixed.hasMore()).isFalse();
    }

    @Test
    void historicalAnswerBeforeRevealStaysRedactedEvenWhenCurrentStateIsRevealed() {
        String roundId = UUID.randomUUID().toString();
        String answer = "{\"userId\":\"%s\",\"answer\":{\"roundId\":\"%s\",\"isCorrect\":true}}".formatted(student.userId(), roundId);
        db.addRawEvent(1, EventType.ANSWER_ACCEPTED, answer);
        db.addRawEvent(2, EventType.ROUND_REVEALED, "{\"roundId\":\"%s\",\"solution\":{}}".formatted(roundId));
        db.addRawEvent(3, EventType.ANSWER_ACCEPTED, answer);
        var page = service.catchup(room, student, query("0", null, null));
        assertThat(page.events().get(0).payload().at("/answer/isCorrect").isNull()).isTrue();
        assertThat(page.events().get(2).payload().at("/answer/isCorrect").asBoolean()).isTrue();
        var laterPage = service.catchup(room, student, query("2", null, null));
        assertThat(laterPage.events().get(0).payload().at("/answer/isCorrect").asBoolean()).isTrue();
        var earlierHead = service.catchup(room, student, query("0", "1", null));
        assertThat(earlierHead.events().get(0).payload().at("/answer/isCorrect").isNull()).isTrue();
        var teacher = new SessionUser(db.ownerId, "教师", "TEACHER");
        assertThat(service.catchup(room, teacher, query("0", null, null)).events().get(0).payload().at("/answer/isCorrect").asBoolean()).isTrue();
    }

    @Test
    void openedRoundUsesEligibilityAndFrozenOptionsFromTheDatabase() {
        String roundId = UUID.randomUUID().toString();
        db.addRawEvent(1, EventType.ROUND_OPENED, """
            {"round":{"roundId":"%s","solution":{"correctOptionIds":["a"]},"eligible":false,
              "options":[{"optionId":"a"},{"optionId":"b"}]}}
            """.formatted(roundId));
        db.jdbc.update("INSERT INTO round_eligibility VALUES (?, ?, ? FORMAT JSON)", roundId, student.userId(), "[\"b\",\"a\"]");
        var roundView = service.catchup(room, student, query("0", null, null)).events().get(0).payload().path("round");
        assertThat(roundView.path("eligible").asBoolean()).isTrue();
        assertThat(roundView.path("solution").isNull()).isTrue();
        assertThat(roundView.path("options").get(0).path("optionId").asText()).isEqualTo("b");
        db.jdbc.update("DELETE FROM round_eligibility");
        assertThat(service.catchup(room, student, query("0", null, null)).events().get(0).payload().at("/round/eligible").asBoolean()).isFalse();
    }

    @Test
    void callTextResolvesParticipantsFromVoiceCallOrEarlierCallChangedEvent() {
        String call = UUID.randomUUID().toString();
        db.addRawEvent(1, EventType.CALL_CHANGED, "{\"call\":{\"callId\":\"%s\",\"teacherId\":\"%s\",\"studentId\":\"%s\"}}"
                .formatted(call, db.ownerId, student.userId()));
        db.addRawEvent(2, EventType.CALL_TEXT, "{\"message\":{\"callId\":\"%s\",\"text\":\"private text\"}}".formatted(call));
        assertThat(service.catchup(room, student, query("1", null, null)).events()).hasSize(1);
        String currentCall = UUID.randomUUID().toString();
        db.jdbc.update("INSERT INTO voice_call VALUES (?, ?, ?, ?)", currentCall, db.roomId, db.ownerId, student.userId());
        db.addRawEvent(3, EventType.CALL_TEXT, "{\"message\":{\"callId\":\"%s\",\"text\":\"private text\"}}".formatted(currentCall));
        assertThat(service.catchup(room, student, query("2", null, null)).events()).hasSize(1);
        var other = new SessionUser(UUID.randomUUID().toString(), "其他学生", "STUDENT");
        db.jdbc.update("INSERT INTO membership VALUES (?, ?, 'JOINED')", db.roomId, other.userId());
        assertThat(service.catchup(room, other, query("0", null, null)).events()).isEmpty();
    }

    @Test
    void aheadAndHeadValidationUseArbitraryPrecisionDecimalCursors() {
        db.addRawEvent(1, EventType.ROUND_CLOSED, "{}");
        expectError("2", null, ErrorCode.CURSOR_AHEAD);
        expectError("999999999999999999999999999999", null, ErrorCode.CURSOR_AHEAD);
        expectError("1", "0", ErrorCode.VALIDATION_FAILED);
        var page = service.catchup(room, student, query("1", null, null));
        assertThat(page.events()).isEmpty();
        assertThat(page.scannedThroughSeq()).isEqualTo("1");
        assertThat(page.hasMore()).isFalse();
    }

    @Test
    void retentionWindowChecksTheEarliestAvailableEventAndTheEmptyRetainedLog() {
        db.addRawEvent(5, EventType.ROUND_CLOSED, "{}");
        expectError("3", null, ErrorCode.CURSOR_EXPIRED);
        assertThat(service.catchup(room, student, query("4", null, null)).scannedThroughSeq()).isEqualTo("5");
        db.jdbc.update("DELETE FROM room_event");
        expectError("4", null, ErrorCode.CURSOR_EXPIRED);
        assertThat(service.catchup(room, student, query("5", null, null)).events()).isEmpty();
        db.jdbc.update("UPDATE classroom_writer SET last_seq = ? WHERE room_id = ?", Long.MAX_VALUE, db.roomId);
        expectError(Long.toString(Long.MAX_VALUE - 1), null, ErrorCode.CURSOR_EXPIRED);
        assertThat(service.catchup(room, student, query(Long.toString(Long.MAX_VALUE), null, null)).hasMore()).isFalse();
    }

    @Test
    void leftMembersCanReplayButKickedAndUnknownMembersAreRejectedBeforeReadingEvents() {
        db.jdbc.update("UPDATE membership SET state = 'LEFT'");
        assertThat(service.catchup(room, student, query("0", null, null)).events()).isEmpty();
        db.jdbc.update("UPDATE membership SET state = 'KICKED'");
        clearInvocations(repository);
        expectError("0", null, ErrorCode.FORBIDDEN);
        verifyNoInteractions(repository);
        db.jdbc.update("DELETE FROM membership");
        expectError("0", null, ErrorCode.FORBIDDEN);
    }

    private EventCatchupQuery query(String after, String until, String limit) {
        return EventCatchupQuery.parse(after, until, limit);
    }

    private void expectError(String after, String until, ErrorCode code) {
        assertThatThrownBy(() -> service.catchup(room, student, query(after, until, null)))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.code()).isEqualTo(code));
    }
}
