package edu.classroom.replay;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomSnapshotService;
import edu.classroom.identity.SessionUser;
import edu.classroom.interaction.InteractionViews;
import edu.classroom.question.RoundViews;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 把内部完整状态裁剪成某个访问者在历史时刻看到的 Snapshot：学生看不到答案与他人作答，
 * 标准答案只在 ROUND_REVEALED 之后可见，选项顺序取开题时冻结的个人顺序。
 */
@Component
public class RoomStateProjector {
    private static final TypeReference<List<String>> IDS = new TypeReference<>() {};
    private static final Set<String> ACTIVE_CALL_STATES = Set.of("INVITED", "CONNECTING", "ACTIVE");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public RoomStateProjector(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public RoomSnapshotService.Snapshot project(RoomState state, SessionUser user, String ownerId, Instant generatedAt) {
        if (state.room == null) throw new IllegalStateException("Snapshot has no classroom state");
        boolean teacher = user.role().equals("TEACHER") && user.userId().equals(ownerId);
        var room = state.room.forUser(user);
        var round = state.activeRoundId == null ? null : state.rounds.get(state.activeRoundId);

        RoundViews.Round activeRound = null;
        RoundViews.Answer myAnswer = null;
        RoundViews.Statistics statistics = null;
        if (round != null) {
            boolean eligible = false;
            List<RoundViews.Option> options = round.options();
            if (!teacher) {
                List<String> order = optionOrder(round.roundId(), user.userId());
                if (order != null) {
                    options = reorder(round, order);
                    eligible = true;
                }
            }
            boolean solutionVisible = teacher || "REVEALED".equals(round.state());
            activeRound = new RoundViews.Round(round.roundId(), round.roomId(), round.questionId(), round.questionVersion(),
                round.state(), round.version(), round.type(), round.stem(), options, round.knowledgePointId(),
                round.durationSeconds(), round.openedAt(), round.deadlineAt(), round.eligibleCount(), eligible,
                solutionVisible ? round.solution() : null, round.sourceRoundId());
            var answers = state.answers.stream().filter(entry -> entry.answer().roundId().equals(round.roundId())).toList();
            if (teacher) {
                statistics = statistics(round, answers, state.throughSeq, generatedAt);
            } else {
                myAnswer = answers.stream().filter(entry -> entry.userId().equals(user.userId())).findFirst()
                    .map(entry -> mask(entry.answer(), solutionVisible)).orElse(null);
            }
        }

        var hands = hands(state, user.userId(), teacher);
        var activeCall = activeCall(state, user.userId());
        var messages = recentMessages(state, user.userId());
        return new RoomSnapshotService.Snapshot(room, Long.toString(state.throughSeq), activeRound, myAnswer, statistics,
            hands, activeCall, messages, generatedAt);
    }

    private RoundViews.Answer mask(RoundViews.Answer answer, boolean solutionVisible) {
        return new RoundViews.Answer(answer.answerId(), answer.roundId(), answer.selectedOptionIds(), answer.acceptedAt(),
            answer.roomSeq(), solutionVisible ? answer.isCorrect() : null);
    }

    private RoundViews.Statistics statistics(RoundViews.Round round, List<RoomState.AnswerEntry> answers, long throughSeq,
                                             Instant generatedAt) {
        int submitted = answers.size();
        int correct = (int) answers.stream().filter(entry -> Boolean.TRUE.equals(entry.answer().isCorrect())).count();
        var counts = new LinkedHashMap<String, Integer>();
        round.options().forEach(option -> counts.put(option.optionId(), 0));
        answers.forEach(entry -> entry.answer().selectedOptionIds().forEach(id -> counts.compute(id, (key, value) -> {
            if (value == null) throw new IllegalStateException("Answer option outside frozen question version");
            return value + 1;
        })));
        int eligible = round.eligibleCount();
        return new RoundViews.Statistics(round.roundId(), eligible, submitted, correct, eligible - submitted,
            eligible == 0 ? null : (double) submitted / eligible,
            submitted == 0 ? null : (double) correct / submitted,
            counts.entrySet().stream().map(entry -> new RoundViews.OptionCount(entry.getKey(), entry.getValue())).toList(),
            Long.toString(throughSeq), generatedAt, "LIVE");
    }

    private List<InteractionViews.Hand> hands(RoomState state, String userId, boolean teacher) {
        var waiting = state.hands.entrySet().stream()
            .filter(entry -> "WAITING".equals(entry.getValue().state()))
            .filter(entry -> teacher || entry.getValue().userId().equals(userId))
            .sorted(Comparator.comparingLong((Map.Entry<String, RoomState.HandEntry> entry) -> queueOrder(entry.getValue()))
                .thenComparing(Map.Entry::getKey))
            .toList();
        if (waiting.isEmpty()) return List.of();
        var names = names(waiting.stream().map(entry -> entry.getValue().userId()).toList());
        return waiting.stream().map(entry -> {
            var hand = entry.getValue();
            return new InteractionViews.Hand(entry.getKey(), hand.userId(), names.getOrDefault(hand.userId(), ""),
                hand.state(), hand.raisedAt(), hand.queueSeq());
        }).toList();
    }

    private long queueOrder(RoomState.HandEntry hand) {
        try {
            return Long.parseLong(hand.queueSeq());
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private InteractionViews.Call activeCall(RoomState state, String userId) {
        var calls = new ArrayList<>(state.calls.values());
        for (int index = calls.size() - 1; index >= 0; index--) {
            var call = calls.get(index);
            if (ACTIVE_CALL_STATES.contains(call.state())
                    && (call.teacherId().equals(userId) || call.studentId().equals(userId))) {
                return call;
            }
        }
        return null;
    }

    private List<InteractionViews.Message> recentMessages(RoomState state, String userId) {
        var visible = state.messages.stream().filter(message -> {
            var call = state.calls.get(message.callId());
            return call != null && (call.teacherId().equals(userId) || call.studentId().equals(userId));
        }).sorted(Comparator.comparingLong((InteractionViews.Message message) -> {
            try {
                return Long.parseLong(message.roomSeq());
            } catch (NumberFormatException e) {
                return Long.MAX_VALUE;
            }
        }).thenComparing(InteractionViews.Message::messageId)).toList();
        if (visible.size() <= 50) return List.copyOf(visible);
        return List.copyOf(visible.subList(visible.size() - 50, visible.size()));
    }

    private List<String> optionOrder(String roundId, String userId) {
        return jdbc.query("SELECT option_order FROM round_eligibility WHERE round_id=? AND user_id=?",
            (row, index) -> row.getString(1), roundId, userId).stream().findFirst()
            .map(json -> {
                try {
                    return mapper.readValue(json, IDS);
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new IllegalStateException("Invalid stored option order", e);
                }
            }).orElse(null);
    }

    private List<RoundViews.Option> reorder(RoundViews.Round round, List<String> order) {
        var byId = new HashMap<String, RoundViews.Option>();
        round.options().forEach(option -> byId.put(option.optionId(), option));
        if (order.size() != byId.size() || new HashSet<>(order).size() != order.size() || !byId.keySet().containsAll(order)) {
            throw new IllegalStateException("Frozen option order does not match question version");
        }
        return order.stream().map(byId::get).toList();
    }

    private Map<String, String> names(List<String> userIds) {
        if (userIds.isEmpty()) return Map.of();
        var unique = new LinkedHashSet<>(userIds);
        String placeholders = String.join(",", Collections.nCopies(unique.size(), "?"));
        var names = new HashMap<String, String>();
        jdbc.query("SELECT user_id,display_name FROM app_user WHERE user_id IN (" + placeholders + ")",
            (org.springframework.jdbc.core.RowCallbackHandler) row -> names.put(row.getString(1), row.getString(2)),
            unique.toArray());
        return names;
    }
}
