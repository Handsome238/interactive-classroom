package edu.classroom.realtime.application;

import edu.classroom.identity.AuthController;
import edu.classroom.realtime.domain.GatewaySession;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import jakarta.servlet.http.HttpServletRequest;
import edu.classroom.identity.SessionUser;
import org.springframework.security.core.Authentication;
import org.springframework.session.SessionRepository;
import org.springframework.stereotype.Component;

@Component
public class GatewaySessionVerifier {
    private final SessionRepository<?> sessions;
    private final Clock clock;

    public GatewaySessionVerifier(SessionRepository<?> sessions, Clock clock) {
        this.sessions = sessions;
        this.clock = clock;
    }

    public boolean valid(GatewaySession context) {
        if (!clock.instant().isBefore(context.expiresAt())) {
            return false;
        }
        var session = sessions.findById(context.sessionId());
        return session != null && session.getAttribute(AuthController.EXPIRES_AT) instanceof Instant until
                && clock.instant().isBefore(until);
    }

    public Optional<GatewaySession> fromRequest(HttpServletRequest request) {
        var session = request.getSession(false);
        var principal = request.getUserPrincipal();
        Object identity = principal instanceof Authentication authentication ? authentication.getPrincipal() : principal;
        if (session == null || !(identity instanceof SessionUser user)
                || !(session.getAttribute(AuthController.EXPIRES_AT) instanceof Instant until)) {
            return Optional.empty();
        }
        var context = new GatewaySession(session.getId(), user, until);
        return valid(context) ? Optional.of(context) : Optional.empty();
    }
}
