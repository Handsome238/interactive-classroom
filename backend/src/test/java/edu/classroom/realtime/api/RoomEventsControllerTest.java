package edu.classroom.realtime.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import edu.classroom.classroom.RoomAccess;
import edu.classroom.identity.CurrentUser;
import edu.classroom.identity.SessionUser;
import edu.classroom.realtime.RealtimeDatabase;
import edu.classroom.realtime.application.EventCatchupService;
import edu.classroom.realtime.application.EventVisibilityProjector;
import edu.classroom.realtime.persistence.RoomEventRepository;
import edu.classroom.shared.api.GlobalExceptionHandler;
import edu.classroom.shared.event.EventType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RoomEventsControllerTest {
    private RealtimeDatabase db;
    private SessionUser student;
    private MockMvc mvc;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        db = new RealtimeDatabase();
        student = new SessionUser(UUID.randomUUID().toString(), "学生", "STUDENT");
        db.jdbc.update("INSERT INTO membership VALUES (?, ?, 'JOINED')", db.roomId, student.userId());
        var mapper = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        registry = new SimpleMeterRegistry();
        var service = new EventCatchupService(new RoomAccess(db.jdbc), new RoomEventRepository(db.jdbc, mapper),
                new EventVisibilityProjector(), registry);
        mvc = MockMvcBuilders.standaloneSetup(new RoomEventsController(new CurrentUser(), service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(student, null, List.of()));
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        registry.close();
    }

    @Test
    void returnsTheApiResponseEnvelopeAndAdvancesEmptyVisiblePages() throws Exception {
        db.addRawEvent(1, EventType.MEMBER_KICKED, "{}");
        db.addRawEvent(2, EventType.ROUND_CREATED, "{}");
        mvc.perform(get(path()).param("afterSeq", "0").param("limit", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.serverTime").isString())
                .andExpect(jsonPath("$.data.events").isEmpty()).andExpect(jsonPath("$.data.scannedThroughSeq").value("1"))
                .andExpect(jsonPath("$.data.headSeq").value("2")).andExpect(jsonPath("$.data.hasMore").value(true));
    }

    @ParameterizedTest
    @CsvSource({"afterSeq,00", "afterSeq,-1", "afterSeq,+1", "afterSeq,1.0", "afterSeq,abc",
            "untilSeq,00", "untilSeq,-1", "untilSeq,abc", "limit,0", "limit,501", "limit,-1",
            "limit,1.5", "limit,abc", "limit,9999999999999999999999"})
    void explicitlyRejectsInvalidQueryStringsAs400(String parameter, String value) throws Exception {
        var request = get(path());
        if (!parameter.equals("afterSeq")) {
            request.param("afterSeq", "0");
        }
        mvc.perform(request.param(parameter, value)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void missingAndEmptyAfterSeqAndMalformedUuidReturn400() throws Exception {
        mvc.perform(get(path())).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get(path()).param("afterSeq", "")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/api/v1/rooms/not-a-uuid/events").param("afterSeq", "0"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/api/v1/rooms/1-1-1-1-1/events").param("afterSeq", "0"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void cursorErrorsReturn409410And400() throws Exception {
        db.addRawEvent(5, EventType.ROUND_CLOSED, "{}");
        mvc.perform(get(path()).param("afterSeq", "6")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CURSOR_AHEAD"));
        mvc.perform(get(path()).param("afterSeq", "0")).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("CURSOR_EXPIRED"));
        mvc.perform(get(path()).param("afterSeq", "5").param("untilSeq", "4"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void leftMembersAreAllowedAndKickedMembersAreForbidden() throws Exception {
        db.jdbc.update("UPDATE membership SET state = 'LEFT'");
        mvc.perform(get(path()).param("afterSeq", "0")).andExpect(status().isOk());
        db.jdbc.update("UPDATE membership SET state = 'KICKED'");
        mvc.perform(get(path()).param("afterSeq", "0")).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        SecurityContextHolder.clearContext();
        mvc.perform(get(path()).param("afterSeq", "0")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
    }

    private String path() {
        return "/api/v1/rooms/" + db.roomId + "/events";
    }
}
