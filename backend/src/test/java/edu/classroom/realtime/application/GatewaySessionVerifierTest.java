package edu.classroom.realtime.application;

import edu.classroom.identity.AuthController;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.TestClock;
import edu.classroom.realtime.domain.GatewaySession;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.session.Session;
import org.springframework.session.MapSessionRepository;
import static org.assertj.core.api.Assertions.*;

class GatewaySessionVerifierTest {
    @Test
    void revocationOnAnotherInstanceIsSeenWithoutRelyingOnLocalSpringEvents() {
        var store = new ConcurrentHashMap<String, Session>();
        var firstInstance = new MapSessionRepository(store);
        var secondInstance = new MapSessionRepository(store);
        var clock = new TestClock();
        var session = firstInstance.createSession();
        session.setAttribute(AuthController.EXPIRES_AT, clock.instant().plusSeconds(60));
        firstInstance.save(session);
        var context = new GatewaySession(session.getId(), new SessionUser("user", "学生", "STUDENT"), clock.instant().plusSeconds(60));
        var verifier = new GatewaySessionVerifier(firstInstance, clock);
        assertThat(verifier.valid(context)).isTrue();
        secondInstance.deleteById(session.getId());
        assertThat(verifier.valid(context)).isFalse();
    }

    @Test
    void bothTheSharedAbsoluteExpiryAndTheConnectionsExpiryAreEnforced() {
        var clock = new TestClock();
        var sessions = new MapSessionRepository(new ConcurrentHashMap<>());
        var session = sessions.createSession();
        session.setAttribute(AuthController.EXPIRES_AT, clock.instant().minusSeconds(1));
        sessions.save(session);
        var user = new SessionUser("user", "学生", "STUDENT");
        var verifier = new GatewaySessionVerifier(sessions, clock);
        assertThat(verifier.valid(new GatewaySession(session.getId(), user, clock.instant().plusSeconds(60)))).isFalse();
        session.setAttribute(AuthController.EXPIRES_AT, clock.instant().plusSeconds(60));
        sessions.save(session);
        assertThat(verifier.valid(new GatewaySession(session.getId(), user, clock.instant().minusSeconds(1)))).isFalse();
    }
}
