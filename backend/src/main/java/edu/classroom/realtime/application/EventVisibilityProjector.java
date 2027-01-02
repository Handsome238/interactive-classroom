package edu.classroom.realtime.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.domain.EventProjectionContext;
import edu.classroom.realtime.domain.EventView;
import edu.classroom.realtime.domain.RoomEvent;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class EventVisibilityProjector {
    public Optional<EventView> project(RoomEvent event, SessionUser viewer, String roomOwnerId,
                                       EventProjectionContext context) {
        String viewerId = viewer.userId();
        // 只复制发给本人的作答。大量不可见答案仍参与扫描和游标推进。
        if (event.type() == edu.classroom.shared.event.EventType.ANSWER_ACCEPTED
                && !viewerId.equals(roomOwnerId) && !viewerId.equals(event.payload().path("userId").asText())) {
            return Optional.empty();
        }
        ObjectNode payload = event.payload().deepCopy();
        if (viewerId.equals(roomOwnerId)) {
            if (payload.get("round") instanceof ObjectNode round) {
                round.put("eligible", false);
            }
            return Optional.of(view(event, payload));
        }
        boolean visible = switch (event.type()) {
            case ROUND_CREATED, MEMBER_KICKED -> false;
            case ROOM_UPDATED, ROOM_STARTED, ROOM_ENDED -> {
                ((ObjectNode) payload.path("room")).putNull("joinCode");
                yield true;
            }
            case MEMBER_JOINED -> viewerId.equals(payload.at("/member/user/userId").asText());
            case MEMBER_LEFT, HAND_CANCELLED -> viewerId.equals(payload.path("userId").asText());
            case HAND_RAISED -> viewerId.equals(payload.at("/hand/userId").asText());
            case ROUND_OPENED -> {
                var round = (ObjectNode) payload.path("round");
                round.putNull("solution");
                List<String> order = context.optionOrders().get(round.path("roundId").asText());
                round.put("eligible", order != null);
                if (order != null) {
                    reorderOptions(round, order);
                }
                yield true;
            }
            case ROUND_CLOSED, ROUND_REVEALED -> true;
            case ANSWER_ACCEPTED -> {
                var answer = (ObjectNode) payload.path("answer");
                Long revealedAt = context.revealedAtSeq().get(answer.path("roundId").asText());
                if (revealedAt == null || revealedAt > event.roomSeq()) {
                    answer.putNull("isCorrect");
                }
                yield true;
            }
            case CALL_CHANGED -> viewerId.equals(payload.at("/call/teacherId").asText())
                    || viewerId.equals(payload.at("/call/studentId").asText());
            case CALL_TEXT -> {
                var call = context.calls().get(payload.at("/message/callId").asText());
                yield call != null && call.includes(viewerId);
            }
        };
        return visible ? Optional.of(view(event, payload)) : Optional.empty();
    }

    private void reorderOptions(ObjectNode round, List<String> order) {
        var options = new HashMap<String, JsonNode>();
        round.path("options").forEach(option -> options.put(option.path("optionId").asText(), option));
        var sorted = round.arrayNode();
        for (String id : order) {
            JsonNode option = options.get(id);
            if (option == null) {
                throw new IllegalStateException("Frozen option is unavailable");
            }
            sorted.add(option);
        }
        round.set("options", sorted);
    }

    private EventView view(RoomEvent event, JsonNode payload) {
        return new EventView(event.eventId(), event.roomId(), Long.toString(event.roomSeq()), event.type(),
                event.occurredAt(), event.schemaVersion(), payload);
    }
}
