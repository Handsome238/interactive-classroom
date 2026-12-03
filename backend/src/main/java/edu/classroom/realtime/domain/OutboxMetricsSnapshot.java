package edu.classroom.realtime.domain;

public record OutboxMetricsSnapshot(long pendingAndClaimed, double oldestPendingAgeSeconds) {
}
