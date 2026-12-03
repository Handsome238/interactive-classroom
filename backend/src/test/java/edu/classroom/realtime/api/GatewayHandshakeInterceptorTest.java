package edu.classroom.realtime.api;

import edu.classroom.identity.AuthController;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.TestClock;
import edu.classroom.realtime.application.GatewaySessionVerifier;
import edu.classroom.realtime.domain.GatewaySession;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.session.MapSessionRepository;
import org.springframework.web.socket.WebSocketHandler;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GatewayHandshakeInterceptorTest {
    @Test
    void validExistingSessionIsCopiedAndMissingExpiredOrDeletedSessionIsRejected() {
        var clock = new TestClock();
        var repository = new MapSessionRepository(new ConcurrentHashMap<>());
        var session = repository.createSession();
        session.setAttribute(AuthController.EXPIRES_AT, clock.instant().plusSeconds(60)); repository.save(session);
        var verifier = new GatewaySessionVerifier(repository, clock);
        var interceptor = new GatewayHandshakeInterceptor(verifier);
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        var handler = mock(WebSocketHandler.class);
        var attributes = new HashMap<String, Object>();
        assertThat(interceptor.beforeHandshake(new ServletServerHttpRequest(request), new ServletServerHttpResponse(response), handler, attributes)).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        var http = new MockHttpSession(null, session.getId());
        http.setAttribute(AuthController.EXPIRES_AT, clock.instant().plusSeconds(60));
        request.setSession(http);
        request.setUserPrincipal(UsernamePasswordAuthenticationToken.authenticated(new SessionUser("user", "学生", "STUDENT"), null, List.of()));
        assertThat(interceptor.beforeHandshake(new ServletServerHttpRequest(request), new ServletServerHttpResponse(response), handler, attributes)).isTrue();
        assertThat(attributes.get(GatewaySession.ATTRIBUTE)).isInstanceOf(GatewaySession.class);
        repository.deleteById(session.getId());
        assertThat(verifier.fromRequest(request)).isEmpty();
        http.setAttribute(AuthController.EXPIRES_AT, clock.instant().minusSeconds(1));
        assertThat(verifier.fromRequest(request)).isEmpty();
    }
}
