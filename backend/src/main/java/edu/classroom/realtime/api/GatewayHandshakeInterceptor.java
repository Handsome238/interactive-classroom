package edu.classroom.realtime.api;

import edu.classroom.realtime.application.GatewaySessionVerifier;
import edu.classroom.realtime.domain.GatewaySession;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Component
public class GatewayHandshakeInterceptor implements HandshakeInterceptor {
    private final GatewaySessionVerifier sessions;

    public GatewayHandshakeInterceptor(GatewaySessionVerifier sessions) { this.sessions = sessions; }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        if (request instanceof ServletServerHttpRequest servlet) {
            var context = sessions.fromRequest(servlet.getServletRequest());
            if (context.isPresent()) {
                attributes.put(GatewaySession.ATTRIBUTE, context.get());
                return true;
            }
        }
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return false;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                WebSocketHandler handler, Exception exception) { }
}
