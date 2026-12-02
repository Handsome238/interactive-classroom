package edu.classroom.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.ClassroomApplication;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import static org.assertj.core.api.Assertions.*;

/** 两个独立 Spring/Tomcat 实例共享真实 MySQL，实际经过 HTTP、CSRF 和 JDBC Session；退出测试时关闭服务器。 */
class TwoNodeClassroomIT extends MySqlIntegrationSupport {
    @Test void classroomAndRevocationRemainConsistentAcrossTwoHttpServers() throws Exception {
        var database = new HashMap<String,Object>();
        database((name, value) -> database.put(name, value.get()));
        try (var first = start("a-http-test", database); var second = start("b-http-test", database)) {
            int a = first.getWebServer().getPort(), b = second.getWebServer().getPort();
            assertThat(a).isNotEqualTo(b);
            var jdbc = first.getBean(JdbcTemplate.class);
            var passwords = first.getBean(PasswordEncoder.class);
            String teacherName = UUID.randomUUID().toString(), studentName = UUID.randomUUID().toString();
            String password = "only-for-two-node-integration";
            for (String role : List.of("TEACHER", "STUDENT")) {
                jdbc.update("INSERT INTO app_user(user_id,username,display_name,role,password_hash) VALUES(?,?,?,?,?)",
                    UUID.randomUUID().toString(), role.equals("TEACHER") ? teacherName : studentName, role, role, passwords.encode(password));
            }
            var teacher = new Client(first.getBean(ObjectMapper.class)); var student = new Client(first.getBean(ObjectMapper.class));
            teacher.login(a, b, teacherName, password);
            var studentIdentity = student.login(b, a, studentName, password);
            var key = UUID.randomUUID(); var input = Map.of("title", "双节点实际 HTTP", "capacity", 1);
            var room = teacher.send(a, "POST", "/rooms", input, key, 201);
            assertThat(teacher.send(b, "POST", "/rooms", input, key, 200)).isEqualTo(room);
            String path = "/rooms/" + room.get("roomId").asText();
            var joinKey = UUID.randomUUID(); var joinInput = Map.of("joinCode", room.get("joinCode").asText());
            var membership = student.send(b, "POST", "/memberships", joinInput, joinKey, 200);
            assertThat(student.send(a, "POST", "/memberships", joinInput, joinKey, 200)).isEqualTo(membership);
            assertThat(student.send(a, "GET", path, null, null, 200).get("joinCode").isNull()).isTrue();
            teacher.send(b, "PATCH", path, Map.of("expectedVersion", 1, "title", "更新后的课堂", "capacity", 1), UUID.randomUUID(), 200);
            teacher.send(a, "POST", path + "/start", Map.of("expectedVersion", 2), UUID.randomUUID(), 200);
            var snapshot = student.send(b, "GET", path + "/snapshot", null, null, 200);
            assertThat(snapshot.get("throughSeq").asText()).isEqualTo("3");
            assertThat(snapshot.at("/room/state").asText()).isEqualTo("RUNNING");
            student.send(a, "POST", path + "/leave", null, UUID.randomUUID(), 200);
            assertThat(teacher.send(b, "GET", path + "/members", null, null, 200).at("/items/0/membershipState").asText()).isEqualTo("LEFT");
            student.send(b, "GET", path + "/snapshot", null, null, 403);
            student.send(b, "POST", "/memberships", joinInput, UUID.randomUUID(), 200);
            teacher.send(a, "POST", path + "/members/" + studentIdentity.get("userId").asText() + "/kick", Map.of("reason", "结束双节点验收"), UUID.randomUUID(), 200);
            assertThat(student.send(b, "POST", "/memberships", joinInput, joinKey, 403).get("code").asText()).isEqualTo("MEMBER_KICKED");
            var endKey = UUID.randomUUID();
            var ended = teacher.send(b, "POST", path + "/end", Map.of("expectedVersion", 3), endKey, 200);
            assertThat(teacher.send(a, "POST", path + "/end", Map.of("expectedVersion", 3), endKey, 200)).isEqualTo(ended);
            assertThat(teacher.send(a, "GET", path + "/snapshot", null, null, 200).get("throughSeq").asText()).isEqualTo("7");
            for (var client : List.of(teacher, student)) {
                client.send(a, "POST", "/auth/logout", null, null, 200);
                client.send(b, "GET", "/auth/me", null, null, 401);
            }
        }
    }

    private ServletWebServerApplicationContext start(String name, Map<String,Object> database) {
        var config = new HashMap<>(database);
        config.put("server.address", "127.0.0.1"); config.put("server.port", 0);
        config.put("management.server.address", "127.0.0.1"); config.put("management.server.port", 0);
        config.put("app.instance-id", name); config.put("app.seed.enabled", false);
        config.put("app.allowed-origins", "https://localhost:8443");
        config.put("app.management.username", "test-monitor"); config.put("app.management.password", "test-only-monitor-password");
        config.put("spring.data.redis.host", "127.0.0.1"); config.put("spring.data.redis.port", 16379);
        config.put("spring.data.redis.password", "test-only-redis");
        config.put("spring.rabbitmq.password", "test-only-rabbit");
        config.put("spring.datasource.hikari.maximum-pool-size", 4);
        config.put("spring.jmx.enabled", false);
        return (ServletWebServerApplicationContext)new SpringApplicationBuilder(ClassroomApplication.class).web(WebApplicationType.SERVLET)
            .initializers(context -> context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("two-node-test", config))).run();
    }

    private static class Client {
        private final ObjectMapper mapper;
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        private String cookie, csrf;
        Client(ObjectMapper mapper) { this.mapper = mapper; }
        JsonNode login(int first, int second, String username, String password) throws Exception {
            csrf = send(first, "GET", "/auth/csrf", null, null, 200).get("csrfToken").asText();
            var session = send(second, "POST", "/auth/login", Map.of("username", username, "password", password), null, 200);
            csrf = session.get("csrfToken").asText(); return session.get("user");
        }
        JsonNode send(int port, String method, String path, Object body, UUID key, int expected) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path)).timeout(Duration.ofSeconds(15))
                .header("Origin", "https://localhost:8443").header("Accept", "application/json");
            if (cookie != null) request.header("Cookie", cookie);
            if (csrf != null && !method.equals("GET")) request.header("X-CSRF-Token", csrf);
            if (key != null) request.header("Idempotency-Key", key.toString());
            var publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body));
            if (body != null) request.header("Content-Type", "application/json");
            var response = http.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).as("%s %s", method, path).isEqualTo(expected);
            response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith("SID=")).findFirst()
                .ifPresent(value -> cookie = value.split(";", 2)[0]);
            var content = mapper.readTree(response.body());
            return expected < 300 ? content.get("data") : content;
        }
    }
}
