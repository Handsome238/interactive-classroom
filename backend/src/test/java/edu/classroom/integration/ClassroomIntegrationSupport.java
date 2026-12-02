package edu.classroom.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomService;
import edu.classroom.classroom.RoomPresence;
import edu.classroom.identity.SessionUser;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public abstract class ClassroomIntegrationSupport extends MySqlIntegrationSupport {
    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected RoomService rooms;
    @Autowired protected PlatformTransactionManager transactions;
    @MockitoBean protected RoomPresence presence;
    protected SessionUser teacher, otherTeacher, student, otherStudent;

    @BeforeEach void users() {
        teacher = user("TEACHER"); otherTeacher = user("TEACHER");
        student = user("STUDENT"); otherStudent = user("STUDENT");
    }

    protected SessionUser user(String role) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO app_user(user_id,username,display_name,role,password_hash) VALUES(?,?,?,?,?)", id, id, role, role, "test-only-unused-hash");
        return new SessionUser(id, role, role);
    }

    protected RequestPostProcessor as(SessionUser user) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(user, null, List.of()));
    }

    protected ResultActions write(HttpMethod method, String path, SessionUser user, Object body, UUID key) throws Exception {
        var request = request(method, "/api/v1" + path).with(as(user)).with(csrf().asHeader());
        if (key != null) request.header("Idempotency-Key", key);
        if (body != null) request.contentType("application/json").content(mapper.writeValueAsBytes(body));
        return mvc.perform(request).andDo(result -> {
            if (result.getResponse().getStatus() == 500 && result.getResolvedException() != null)
                throw new AssertionError("Unexpected HTTP 500", result.getResolvedException());
        });
    }

    protected JsonNode data(ResultActions result) throws Exception { return mapper.readTree(result.andReturn().getResponse().getContentAsByteArray()).get("data"); }

    protected JsonNode createRoom(int capacity) throws Exception {
        return data(write(HttpMethod.POST, "/rooms", teacher, Map.of("title", "原始课堂", "capacity", capacity), UUID.randomUUID()).andExpect(status().isCreated()));
    }

    protected void member(String roomId, SessionUser user, String state) {
        jdbc.update("INSERT INTO membership(room_id,user_id,state) VALUES(?,?,?)", roomId, user.userId(), state);
    }

    protected long seq(String roomId) { return jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=?", Long.class, roomId); }
    protected int events(String roomId) { return jdbc.queryForObject("SELECT COUNT(*) FROM room_event WHERE room_id=?", Integer.class, roomId); }
}
