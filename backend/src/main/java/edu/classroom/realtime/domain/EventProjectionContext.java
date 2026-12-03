package edu.classroom.realtime.domain;

import java.util.List;
import java.util.Map;

public record EventProjectionContext(Map<String, Long> revealedAtSeq,
                                     Map<String, List<String>> optionOrders,
                                     Map<String, CallParticipants> calls) {
    public static final EventProjectionContext EMPTY = new EventProjectionContext(Map.of(), Map.of(), Map.of());

    public EventProjectionContext {
        revealedAtSeq = Map.copyOf(revealedAtSeq);
        optionOrders = Map.copyOf(optionOrders);
        calls = Map.copyOf(calls);
    }

    public record CallParticipants(String teacherId, String studentId) {
        public boolean includes(String userId) {
            return userId.equals(teacherId) || userId.equals(studentId);
        }
    }
}
