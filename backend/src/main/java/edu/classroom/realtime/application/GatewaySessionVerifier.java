package edu.classroom.realtime.application;

import edu.classroom.identity.AuthController;
import edu.classroom.realtime.domain.GatewaySession;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import jakarta.servlet.http.HttpServletRequest;
import edu.classroom.identity.SessionUser;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.stereotype.Component;

@Component
public class GatewaySessionVerifier {
    private final SessionRepository<?> sessions;
    private final Clock clock;
    private final JdbcTemplate jdbc;

    @Autowired
    public GatewaySessionVerifier(SessionRepository<?> sessions, Clock clock, ObjectProvider<JdbcTemplate> jdbc) {
        this(sessions, clock, jdbc.getIfAvailable());
    }

    public GatewaySessionVerifier(SessionRepository<?> sessions, Clock clock) {
        this(sessions, clock, (JdbcTemplate) null);
    }

    private GatewaySessionVerifier(SessionRepository<?> sessions, Clock clock, JdbcTemplate jdbc) {
        this.sessions = sessions;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    public boolean valid(GatewaySession context) {
        if (!clock.instant().isBefore(context.expiresAt())) {
            return false;
        }
        if (jdbc != null && sessions instanceof JdbcIndexedSessionRepository) {
            // 仅按唯一索引核对共享会话仍存在且未过期，避免每次推送/心跳反序列化完整属性表。
            var expiry = jdbc.query("SELECT EXPIRY_TIME FROM SPRING_SESSION WHERE SESSION_ID = ?",
                    (rs, row) -> rs.getLong(1), context.sessionId());
            return !expiry.isEmpty() && expiry.get(0) > clock.millis();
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
