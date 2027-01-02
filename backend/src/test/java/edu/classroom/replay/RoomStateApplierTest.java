package edu.classroom.replay;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import edu.classroom.realtime.domain.RoomEvent;
import edu.classroom.shared.event.EventType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 事件→状态的唯一转换函数：快照生成与回放都依赖它，因此单独验证状态推进语义。 */
class RoomStateApplierTest {
    private final ObjectMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
    private final RoomStateApplier applier = new RoomStateApplier(mapper);
    private final String roomId = UUID.randomUUID().toString();
    private final String ownerId = UUID.randomUUID().toString();
    private final String roundId = UUID.randomUUID().toString();
    private final String studentId = UUID.randomUUID().toString();

    @Test
    void openedRoundBecomesActiveAndAnswersAdvanceTheState() {
        var state = new RoomState();
        apply(state, 1, EventType.ROOM_STARTED, Map.of("room", room("RUNNING", 2)));
        apply(state, 2, EventType.ROUND_OPENED, Map.of("round", round("OPEN", 2, null)));

        assertThat(state.activeRoundId).isEqualTo(roundId);
        assertThat(state.rounds).containsKey(roundId);
        assertThat(state.throughSeq).isEqualTo(2);

        apply(state, 3, EventType.ANSWER_ACCEPTED, Map.of("userId", studentId, "answer", answer("3", null)));

        assertThat(state.answers).hasSize(1);
        // 载荷省略 isCorrect 时按冻结答案重新判定，保证统计不依赖载荷写法。
        assertThat(state.answers.get(0).answer().isCorrect()).isTrue();
        assertThat(state.throughSeq).isEqualTo(3);
    }

    @Test
    void openingNextRoundBoundsSnapshotWithoutChangingEarlierReplay() {
        var state = new RoomState();
        var codec = new RoomStateCodec(mapper);
        apply(state, 1, EventType.ROUND_OPENED, Map.of("round", round("OPEN", 2, null)));
        apply(state, 2, EventType.ANSWER_ACCEPTED, Map.of("userId", studentId, "answer", answer("2", true)));
        apply(state, 3, EventType.ROUND_CLOSED, Map.of("roundId", roundId, "version", 3));
        String second = UUID.randomUUID().toString();
        var draft = round("DRAFT", 1, null);
        draft.put("roundId", second);
        apply(state, 4, EventType.ROUND_CREATED, Map.of("round", draft));
        String previous = codec.write(state);
        assertThat(state.answers).hasSize(1);
        var next = round("OPEN", 2, null);
        next.put("roundId", second);
        apply(state, 5, EventType.ROUND_OPENED, Map.of("round", next));
        assertThat(codec.read(codec.write(state)).answers).isEmpty();
        assertThat(state.rounds).containsKeys(roundId, second);
        assertThat(state.activeRoundId).isEqualTo(second);
        var earlier = codec.read(previous);
        assertThat(earlier.activeRoundId).isEqualTo(roundId);
        assertThat(earlier.answers).singleElement().satisfies(a -> assertThat(a.userId()).isEqualTo(studentId));
    }

    @Test
    void revealIsTheOnlyMomentTheSolutionBecomesVisible() {
        var state = new RoomState();
        apply(state, 1, EventType.ROUND_OPENED, Map.of("round", round("OPEN", 2, null)));
        assertThat(state.rounds.get(roundId).state()).isEqualTo("OPEN");

        apply(state, 2, EventType.ROUND_CLOSED, Map.of("roundId", roundId, "version", 3));
        assertThat(state.rounds.get(roundId).state()).isEqualTo("CLOSED");
        assertThat(state.rounds.get(roundId).solution()).isNotNull();

        apply(state, 3, EventType.ROUND_REVEALED, Map.of("roundId", roundId, "version", 4,
            "solution", Map.of("correctOptionIds", List.of("a"), "explanation", "只有A正确")));
        assertThat(state.rounds.get(roundId).state()).isEqualTo("REVEALED");
        assertThat(state.rounds.get(roundId).version()).isEqualTo(4);
        assertThat(state.rounds.get(roundId).solution().correctOptionIds()).containsExactly("a");
    }

    @Test
    void invitationRemovesTheHandFromTheWaitingQueue() {
        var state = new RoomState();
        String handId = UUID.randomUUID().toString();
        apply(state, 4, EventType.HAND_RAISED, Map.of("hand", hand(handId, "WAITING")));
        assertThat(state.hands.get(handId).state()).isEqualTo("WAITING");

        apply(state, 5, EventType.CALL_CHANGED, Map.of("call", call(handId, "INVITED")));

        assertThat(state.hands.get(handId).state()).isEqualTo("SELECTED");
        assertThat(state.calls).hasSize(1);
    }

    @Test
    void cancelledHandStopsWaiting() {
        var state = new RoomState();
        String handId = UUID.randomUUID().toString();
        apply(state, 4, EventType.HAND_RAISED, Map.of("hand", hand(handId, "WAITING")));
        apply(state, 5, EventType.HAND_CANCELLED, Map.of("handId", handId, "userId", studentId));
        assertThat(state.hands.get(handId).state()).isEqualTo("CANCELLED");
    }

    @Test
    void callTextKeepsOrderOfPersistence() {
        var state = new RoomState();
        String callId = UUID.randomUUID().toString();
        apply(state, 1, EventType.CALL_CHANGED, Map.of("call", call(callId, "ACTIVE", null)));
        apply(state, 2, EventType.CALL_TEXT, Map.of("message", message("2", callId, "第一条")));
        apply(state, 3, EventType.CALL_TEXT, Map.of("message", message("3", callId, "第二条")));
        assertThat(state.messages).extracting(m -> m.text()).containsExactly("第一条", "第二条");
    }

    @Test
    void missingBaselineRoundIsReportedInsteadOfSilentlyIgnored() {
        var state = new RoomState();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            apply(state, 2, EventType.ROUND_CLOSED, Map.of("roundId", roundId, "version", 3)))
            .isInstanceOf(IllegalStateException.class);
    }

    private void apply(RoomState state, long seq, EventType type, Object payload) {
        applier.apply(state, new RoomEvent(UUID.randomUUID().toString(), roomId, seq, type, Instant.now(), 1,
            mapper.valueToTree(payload)));
    }

    private Map<String, Object> room(String state, int version) {
        return Map.of("roomId", roomId, "title", "回放课堂", "ownerId", ownerId, "state", state, "version", version,
            "capacity", 200, "joinCode", "123456", "createdAt", "2026-12-02T02:00:00.000Z", "endedAt", mapper.nullNode());
    }

    private Map<String, Object> round(String state, int version, Map<String, Object> solution) {
        var map = new java.util.HashMap<String, Object>();
        map.put("roundId", roundId);
        map.put("roomId", roomId);
        map.put("questionId", UUID.randomUUID().toString());
        map.put("questionVersion", 1);
        map.put("state", state);
        map.put("version", version);
        map.put("type", "SINGLE");
        map.put("stem", "哪项正确");
        map.put("options", List.of(Map.of("optionId", "a", "text", "A"), Map.of("optionId", "b", "text", "B")));
        map.put("knowledgePointId", UUID.randomUUID().toString());
        map.put("durationSeconds", 60);
        map.put("openedAt", "2026-12-02T02:00:00.000Z");
        map.put("deadlineAt", "2026-12-02T02:01:00.000Z");
        map.put("eligibleCount", 2);
        map.put("eligible", false);
        map.put("solution", solution == null ? Map.of("correctOptionIds", List.of("a"), "explanation", "只有A正确") : solution);
        map.put("sourceRoundId", mapper.nullNode());
        return map;
    }

    private Map<String, Object> answer(String seq, Boolean correct) {
        var map = new java.util.HashMap<String, Object>();
        map.put("answerId", UUID.randomUUID().toString());
        map.put("roundId", roundId);
        map.put("selectedOptionIds", List.of("a"));
        map.put("acceptedAt", "2026-12-02T02:00:12.300Z");
        map.put("roomSeq", seq);
        map.put("isCorrect", correct == null ? mapper.nullNode() : correct);
        return map;
    }

    private Map<String, Object> hand(String handId, String state) {
        return Map.of("handId", handId, "userId", studentId, "displayName", "示例学生", "state", state,
            "raisedAt", "2026-12-02T02:00:05.000Z", "queueSeq", "4");
    }

    private Map<String, Object> call(String handId, String state) {
        return call(UUID.randomUUID().toString(), state, handId);
    }

    private Map<String, Object> call(String callId, String state, String handId) {
        var map = new java.util.HashMap<String, Object>();
        map.put("callId", callId);
        map.put("roomId", roomId);
        map.put("teacherId", ownerId);
        map.put("studentId", studentId);
        map.put("state", state);
        map.put("mediaMode", "AUDIO");
        map.put("version", 1);
        map.put("expiresAt", "2026-12-02T02:00:30.000Z");
        map.put("teacherConnected", false);
        map.put("studentConnected", false);
        map.put("handId", handId == null ? mapper.nullNode() : handId);
        return map;
    }

    private Map<String, Object> message(String seq, String callId, String text) {
        return Map.of("messageId", UUID.randomUUID().toString(), "callId", callId, "senderId", studentId,
            "text", text, "sentAt", "2026-12-02T02:00:20.000Z", "roomSeq", seq);
    }
}
