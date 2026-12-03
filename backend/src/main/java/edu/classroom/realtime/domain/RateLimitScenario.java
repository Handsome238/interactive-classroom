package edu.classroom.realtime.domain;

public enum RateLimitScenario {
    LOGIN_FAILURE(10, 60_000, 10), JOIN_ROOM(10, 60_000, 10),
    ANSWER_SUBMIT(5, 1000, 5), HAND_ACTION(2, 1000, 2), CALL_MESSAGE(2, 1000, 2),
    TELEMETRY(5, 1000, 5), OBSERVABILITY(1, 1000, 1), RTC_SIGNALING(50, 1000, 100);

    private final int limit;
    private final long windowMs;
    private final int burst;

    RateLimitScenario(int limit, long windowMs, int burst) {
        this.limit = limit;
        this.windowMs = windowMs;
        this.burst = burst;
    }

    public int limit() { return limit; }
    public long windowMs() { return windowMs; }
    public int burst() { return burst; }
}
