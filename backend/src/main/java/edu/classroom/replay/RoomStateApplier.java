package edu.classroom.replay;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomModels;
import edu.classroom.interaction.InteractionViews;
import edu.classroom.question.RoundViews;
import edu.classroom.realtime.domain.RoomEvent;
import edu.classroom.shared.event.EventType;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 唯一的事件→状态转换函数。历史快照生成与回放重建都调用它，保证两者对同一事件序列得到同一状态。
 * 只读取持久化事件；心跳、统计推送、SDP/ICE 不在事件集合内。
 */
@Component
public class RoomStateApplier {
    private final ObjectMapper mapper;

    public RoomStateApplier(ObjectMapper mapper) {
        this.mapper = mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public void apply(RoomState state, RoomEvent event) {
        JsonNode payload = event.payload();
        switch (event.type()) {
            case ROOM_UPDATED, ROOM_STARTED, ROOM_ENDED -> state.room = value(payload.path("room"), RoomModels.Room.class);
            case ROUND_CREATED, ROUND_OPENED -> {
                var round = value(payload.path("round"), RoundViews.Round.class);
                state.rounds.put(round.roundId(), round);
                if (event.type() == EventType.ROUND_OPENED) {
                    // 回放定位只会向前应用事件，投影只读取当前轮的答案。旧轮次由目标序号之前
                    // 的快照和事件重建，不能在后续每份快照里重复保存全部历史答案。
                    if (!round.roundId().equals(state.activeRoundId)) state.answers.clear();
                    state.activeRoundId = round.roundId();
                }
            }
            case ROUND_CLOSED -> transition(state, payload, "CLOSED", null);
            case ROUND_REVEALED -> transition(state, payload, "REVEALED", value(payload.path("solution"), RoundViews.Solution.class));
            case ANSWER_ACCEPTED -> {
                String userId = payload.path("userId").asText();
                var answer = value(payload.path("answer"), RoundViews.Answer.class);
                state.answers.add(new RoomState.AnswerEntry(userId, judge(state, answer)));
            }
            case HAND_RAISED -> {
                JsonNode hand = payload.path("hand");
                state.hands.put(hand.path("handId").asText(), new RoomState.HandEntry(hand.path("userId").asText(),
                    hand.path("state").asText("WAITING"), time(hand.path("raisedAt")), hand.path("queueSeq").asText()));
            }
            case HAND_CANCELLED -> {
                String handId = payload.path("handId").asText();
                var hand = state.hands.get(handId);
                if (hand != null) state.hands.put(handId, new RoomState.HandEntry(hand.userId(), "CANCELLED", hand.raisedAt(), hand.queueSeq()));
            }
            case CALL_CHANGED -> {
                var call = value(payload.path("call"), InteractionViews.Call.class);
                state.calls.remove(call.callId());
                state.calls.put(call.callId(), call);
                // 被邀请的举手同时离开 WAITING 队列；D 可能不再单独发送 HAND_CANCELLED。
                if (call.handId() != null && List.of("INVITED", "CONNECTING", "ACTIVE").contains(call.state())) {
                    var hand = state.hands.get(call.handId());
                    if (hand != null) state.hands.put(call.handId(),
                        new RoomState.HandEntry(hand.userId(), "SELECTED", hand.raisedAt(), hand.queueSeq()));
                }
            }
            case CALL_TEXT -> state.messages.add(value(payload.path("message"), InteractionViews.Message.class));
            case MEMBER_JOINED, MEMBER_LEFT, MEMBER_KICKED -> { /* 成员资格决定访问权，属于当前授权而不是回放内容。 */ }
        }
        state.throughSeq = event.roomSeq();
    }

    private void transition(RoomState state, JsonNode payload, String target, RoundViews.Solution solution) {
        String roundId = payload.path("roundId").asText();
        var round = state.rounds.get(roundId);
        if (round == null) throw new IllegalStateException("Round state change without ROUND_OPENED: " + roundId);
        int version = payload.path("version").asInt(round.version());
        state.rounds.put(roundId, new RoundViews.Round(round.roundId(), round.roomId(), round.questionId(), round.questionVersion(),
            target, version, round.type(), round.stem(), round.options(), round.knowledgePointId(), round.durationSeconds(),
            round.openedAt(), round.deadlineAt(), round.eligibleCount(), false,
            target.equals("REVEALED") ? solution : round.solution(), round.sourceRoundId()));
    }

    /**
     * 事件载荷里的 isCorrect 是内部真值；若写入方省略（学生视图裁剪），按冻结的正确答案重新判定，
     * 保证统计与回放不因载荷差异改变。
     */
    private RoundViews.Answer judge(RoomState state, RoundViews.Answer answer) {
        if (answer.isCorrect() != null) return answer;
        var round = state.rounds.get(answer.roundId());
        if (round == null || round.solution() == null) return answer;
        Set<String> selected = new HashSet<>(answer.selectedOptionIds());
        Set<String> correct = new HashSet<>(round.solution().correctOptionIds());
        return new RoundViews.Answer(answer.answerId(), answer.roundId(), answer.selectedOptionIds(), answer.acceptedAt(),
            answer.roomSeq(), Objects.equals(selected, correct));
    }

    private <T> T value(JsonNode node, Class<T> type) {
        try {
            return mapper.treeToValue(node, type);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Event payload does not match " + type.getSimpleName(), e);
        }
    }

    private Instant time(JsonNode node) {
        return node.isTextual() ? Instant.parse(node.asText()) : null;
    }
}
