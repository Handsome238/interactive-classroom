package edu.classroom.realtime.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.identity.AuthController;
import edu.classroom.realtime.domain.WireEnvelope;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.socket.*;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "management.server.port=0")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoomWebSocketEndpointTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired ObjectMapper mapper;
    @LocalServerPort int port;

    @Test
    void realEndpointAcceptsLoggedInSidSendsHelloAndPongAndLogoutCloses4401() throws Exception {
        String username = "ws-" + UUID.randomUUID();
        String password = "websocket-test-password";
        jdbc.update("INSERT INTO app_user VALUES(?,?,?,?,?,TRUE)", UUID.randomUUID().toString(), username, "实时测试学生", "STUDENT", passwords.encode(password));
        var pre = mvc.perform(get("/api/v1/auth/csrf")).andExpect(status().isOk()).andReturn();
        String csrf = mapper.readTree(pre.getResponse().getContentAsString()).at("/data/csrfToken").asText();
        var login = mvc.perform(post("/api/v1/auth/login").cookie(pre.getResponse().getCookie("SID")).header("X-CSRF-Token", csrf)
                .contentType("application/json").content(mapper.writeValueAsString(new AuthController.LoginRequest(username, password))))
                .andExpect(status().isOk()).andReturn();
        Cookie cookie = login.getResponse().getCookie("SID");
        String loginCsrf = mapper.readTree(login.getResponse().getContentAsString()).at("/data/csrfToken").asText();
        BlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
        BlockingQueue<CloseStatus> closes = new LinkedBlockingQueue<>();
        var clientHandler = new TextWebSocketHandler() {
            @Override protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
                messages.add(mapper.readTree(message.getPayload()));
            }
            @Override public void afterConnectionClosed(WebSocketSession session, CloseStatus status) { closes.add(status); }
        };
        var headers = new WebSocketHttpHeaders();
        headers.add("Cookie", "SID=" + cookie.getValue());
        headers.setOrigin("https://localhost:8443");
        var client = new StandardWebSocketClient();
        try (var socket = client.execute(clientHandler, headers, URI.create("ws://localhost:" + port + "/ws/v1")).get(5, TimeUnit.SECONDS)) {
            JsonNode hello = messages.poll(5, TimeUnit.SECONDS);
            assertThat(hello).isNotNull();
            assertThat(hello.path("type").asText()).isEqualTo("server.hello");
            var ping = new WireEnvelope(1, "ping", UUID.randomUUID().toString(), null, null, Instant.now(), mapper.valueToTree(Map.of("clientSendMs", 123)));
            socket.sendMessage(new TextMessage(mapper.writeValueAsString(ping)));
            JsonNode pong = messages.poll(5, TimeUnit.SECONDS);
            assertThat(pong).isNotNull();
            assertThat(pong.path("type").asText()).isEqualTo("pong");
            assertThat(pong.path("replyTo").asText()).isEqualTo(ping.msgId());
            mvc.perform(post("/api/v1/auth/logout").cookie(cookie).header("X-CSRF-Token", loginCsrf)).andExpect(status().isOk());
            CloseStatus closed = closes.poll(5, TimeUnit.SECONDS);
            assertThat(closed).isNotNull();
            assertThat(closed.getCode()).isEqualTo(4401);
        }
    }
}
