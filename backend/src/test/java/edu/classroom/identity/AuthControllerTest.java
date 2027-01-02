package edu.classroom.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("test")
class AuthControllerTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired JdbcIndexedSessionRepository sessions;
    private static final String PASSWORD="test-password-only-2026";

    @BeforeEach void seed() {
        if(jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE username='teacher01'",Integer.class)==0)
            jdbc.update("INSERT INTO app_user VALUES(?,?,?,?,?,TRUE)",UUID.randomUUID().toString(),"teacher01","测试教师","TEACHER",passwords.encode(PASSWORD));
    }
    record Login(Cookie cookie,String csrf) {}
    Login login() throws Exception {
        var pre=mvc.perform(get("/api/v1/auth/csrf")).andExpect(status().isOk()).andReturn();
        var csrf=mapper.readTree(pre.getResponse().getContentAsString()).at("/data/csrfToken").asText();
        var oldCookie=pre.getResponse().getCookie("SID");
        var result=mvc.perform(post("/api/v1/auth/login").cookie(oldCookie).header("X-CSRF-Token",csrf)
            .contentType("application/json").content(mapper.writeValueAsString(new AuthController.LoginRequest("teacher01",PASSWORD))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.user.role").value("TEACHER")).andReturn();
        var cookie=result.getResponse().getCookie("SID");
        assertThat(cookie).isNotNull();assertThat(cookie.getValue()).isNotEqualTo(oldCookie.getValue());
        assertThat(result.getResponse().getHeaders("Set-Cookie").toString()).contains("HttpOnly","Secure","SameSite=Strict");
        String newCsrf=mapper.readTree(result.getResponse().getContentAsString()).at("/data/csrfToken").asText();
        assertThat(newCsrf).isNotEqualTo(csrf);
        var userFields=new java.util.HashSet<String>();
        mapper.readTree(result.getResponse().getContentAsString()).at("/data/user").fieldNames().forEachRemaining(userFields::add);
        assertThat(userFields).containsExactlyInAnyOrder("userId","displayName","role");
        // 会话固定防护：旧的预登录 Cookie 不能读取新身份。
        mvc.perform(get("/api/v1/auth/me").cookie(oldCookie)).andExpect(status().isUnauthorized());
        return new Login(cookie,newCsrf);
    }
    @Test void loginPersistsSharedSessionAndLogoutRevokesIt() throws Exception {
        var login=login();
        mvc.perform(get("/api/v1/auth/me").cookie(login.cookie())).andExpect(status().isOk()).andExpect(jsonPath("$.data.displayName").value("测试教师"));
        // 再次登录时销毁旧会话并签发新会话，旧 Cookie 不可继续访问。
        var relogin=mvc.perform(post("/api/v1/auth/login").cookie(login.cookie()).header("X-CSRF-Token",login.csrf())
            .contentType("application/json").content(mapper.writeValueAsString(new AuthController.LoginRequest("teacher01",PASSWORD))))
            .andExpect(status().isOk()).andReturn();
        var rotated=relogin.getResponse().getCookie("SID");
        String rotatedCsrf=mapper.readTree(relogin.getResponse().getContentAsString()).at("/data/csrfToken").asText();
        assertThat(rotated).isNotNull();assertThat(rotated.getValue()).isNotEqualTo(login.cookie().getValue());
        mvc.perform(get("/api/v1/auth/me").cookie(login.cookie())).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/auth/me").cookie(rotated)).andExpect(status().isOk());
        mvc.perform(post("/api/v1/auth/logout").cookie(rotated).header("X-CSRF-Token",rotatedCsrf)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/auth/me").cookie(rotated)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }
    @Test void absoluteExpiryIsEnforcedEvenWhenSessionHasRecentActivity() throws Exception {
        var login=login();
        String id=new String(Base64.getDecoder().decode(login.cookie().getValue()),StandardCharsets.UTF_8);
        var session=sessions.findById(id);assertThat(session).isNotNull();
        ((org.springframework.session.Session)session).setAttribute(AuthController.EXPIRES_AT,Instant.now().minusSeconds(1));sessions.save(session);
        mvc.perform(get("/api/v1/auth/me").cookie(login.cookie())).andExpect(status().isUnauthorized());
        assertThat(sessions.findById(id)).isNull();
    }
    @Test void missingCsrfAndForeignOriginAreRejected() throws Exception {
        mvc.perform(post("/api/v1/auth/login").contentType("application/json").content("{}"))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(get("/api/v1/auth/csrf").header("Origin","https://untrusted.example"))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));
    }
    @Test void sessionIndexUsesStableUserIdEvenForLongDisplayName() throws Exception {
        String display="测".repeat(50);
        jdbc.update("UPDATE app_user SET display_name=? WHERE username='teacher01'",display);
        try { var auth=login();mvc.perform(get("/api/v1/auth/me").cookie(auth.cookie())).andExpect(status().isOk()).andExpect(jsonPath("$.data.displayName").value(display)); }
        finally { jdbc.update("UPDATE app_user SET display_name='测试教师' WHERE username='teacher01'"); }
    }
    @Test void responseFollowsEnvelopeAndUnknownFieldsCannotSetRole() throws Exception {
        var pre=mvc.perform(get("/api/v1/auth/csrf")).andExpect(jsonPath("$.code").value("OK"))
            .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.serverTime").isString()).andReturn();
        var csrf=mapper.readTree(pre.getResponse().getContentAsString()).at("/data/csrfToken").asText();
        mvc.perform(post("/api/v1/auth/login").cookie(pre.getResponse().getCookie("SID")).header("X-CSRF-Token",csrf)
            .contentType("application/json").content("{\"username\":\"teacher01\",\"password\":\""+PASSWORD+"\",\"role\":\"TEACHER\"}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }
    @Test void eleventhFailedLoginReturns429AndRetryAfter() throws Exception {
        var pre=mvc.perform(get("/api/v1/auth/csrf")).andExpect(status().isOk()).andReturn();
        var token=mapper.readTree(pre.getResponse().getContentAsString()).at("/data/csrfToken").asText();
        var cookie=pre.getResponse().getCookie("SID");
        String username="missing-"+UUID.randomUUID();
        String body=mapper.writeValueAsString(new AuthController.LoginRequest(username,"wrong-password-only"));
        for(int i=0;i<10;i++) mvc.perform(post("/api/v1/auth/login").cookie(cookie).header("X-CSRF-Token",token)
            .with(request->{request.setRemoteAddr("198.51.100.11");return request;}).contentType("application/json").content(body))
            .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_FAILED"));
        var result=mvc.perform(post("/api/v1/auth/login").cookie(cookie).header("X-CSRF-Token",token)
            .with(request->{request.setRemoteAddr("198.51.100.11");return request;}).contentType("application/json").content(body))
            .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("RATE_LIMITED"))
            .andExpect(header().exists("Retry-After")).andReturn();
        assertThat(Long.parseLong(result.getResponse().getHeader("Retry-After"))).isBetween(1L,60L);
    }
}
