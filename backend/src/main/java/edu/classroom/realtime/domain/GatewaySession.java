package edu.classroom.realtime.domain;

import edu.classroom.identity.SessionUser;
import java.time.Instant;

public record GatewaySession(String sessionId, SessionUser user, Instant expiresAt) {
    public static final String ATTRIBUTE = "realtime.session";
}
