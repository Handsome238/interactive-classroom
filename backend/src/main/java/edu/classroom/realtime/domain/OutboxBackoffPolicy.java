package edu.classroom.realtime.domain;

public final class OutboxBackoffPolicy {
    private static final int[] DELAYS = {1, 2, 5, 10, 30};

    public int delaySeconds(int nextAttempts) {
        if (nextAttempts < 1) {
            throw new IllegalArgumentException("Attempts must be positive");
        }
        return DELAYS[Math.min(nextAttempts, DELAYS.length) - 1];
    }
}
