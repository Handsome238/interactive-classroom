package edu.classroom.realtime.domain;

import java.util.List;

public record EventPage(List<EventView> events, String scannedThroughSeq, String headSeq, boolean hasMore) {
    public EventPage {
        events = List.copyOf(events);
    }
}
