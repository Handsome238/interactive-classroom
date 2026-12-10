package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.classroom.classroom.RoomSnapshotService;
import edu.classroom.identity.SessionUser;
import edu.classroom.replay.ReplayModels;
import edu.classroom.replay.ReplayService;
import edu.classroom.replay.ReplaySnapshotService;
import edu.classroom.replay.RoomStateProjector;
import edu.classroom.replay.RoomStateService;
import edu.classroom.shared.event.EventAppender;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/** API-42/43：固定上界、快照定位、历史公布状态裁剪，以及回放重建与快照/实时视图的一致性（T12/I16）。 */
class ReplayIT extends ClassroomIntegrationSupport {
    @Autowired EventAppender eventAppender;
    @Autowired ClassroomWriter classroomWriter;
    @Autowired ReplaySnapshotService snapshotGenerator;
    @Autowired RoomStateService stateService;
    @Autowired RoomStateProjector projector;
    @Autowired RoomSnapshotService liveSnapshots;
    @Autowired ReplayService replayService;
    private ReplayFixtures fixtures;

    @BeforeEach
    void fixtures() {
        fixtures = new ReplayFixtures(jdbc, mapper, transactions, classroomWriter, eventAppender);
    }

    @Test
    void manifestFixesHeadSeqAndReportsTheContractSnapshotsInterval() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 3);
        String round = openRound(roomId, students, "事务与幂等");
        fixtures.answer(roomId, round, students.get(0).userId(), List.of("a"), true);

        var result = mvc.perform(get("/api/v1/rooms/" + roomId + "/replay").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.roomId").value(roomId))
            .andExpect(jsonPath("$.data.firstSeq").value("1"))
            .andExpect(jsonPath("$.data.headSeq").value(Long.toString(seq(roomId))))
            .andExpect(jsonPath("$.data.snapshotIntervalEvents").value(200))
            .andExpect(jsonPath("$.data.mediaIncluded").value(false))
            .andReturn();
        int duration = mapper.readTree(result.getResponse().getContentAsByteArray()).at("/data/durationMs").asInt();
        assertThat(duration).isNotNegative();
    }

    @Test
    void snapshotBeforeRevealHidesTheSolutionFromStudentsAndRevealExposesIt() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 2);
        String round = openRound(roomId, students, "公布边界");
        fixtures.answer(roomId, round, students.get(0).userId(), List.of("a"), true);
        fixtures.close(roomId, round);
        long closedSeq = seq(roomId);
        assertThat(snapshotGenerator.generate(java.util.UUID.fromString(roomId))).isTrue();

        mvc.perform(get(snapshotUrl(roomId, closedSeq)).with(as(students.get(0))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.requestedSeq").value(Long.toString(closedSeq)))
            .andExpect(jsonPath("$.data.snapshotSeq").value(Long.toString(closedSeq)))
            .andExpect(jsonPath("$.data.snapshot.activeRound.state").value("CLOSED"))
            .andExpect(jsonPath("$.data.snapshot.activeRound.solution").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$.data.snapshot.myAnswer.isCorrect").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$.data.snapshot.statistics").value(org.hamcrest.Matchers.nullValue()));

        // 教师在任何时刻都能看到标准答案。
        mvc.perform(get(snapshotUrl(roomId, closedSeq)).with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.snapshot.activeRound.solution.correctOptionIds[0]").value("a"))
            .andExpect(jsonPath("$.data.snapshot.statistics.submittedCount").value(1));

        fixtures.reveal(roomId, round);
        long revealedSeq = seq(roomId);
        assertThat(snapshotGenerator.generate(java.util.UUID.fromString(roomId))).isTrue();

        mvc.perform(get(snapshotUrl(roomId, revealedSeq)).with(as(students.get(0))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.snapshotSeq").value(Long.toString(revealedSeq)))
            .andExpect(jsonPath("$.data.snapshot.activeRound.state").value("REVEALED"))
            .andExpect(jsonPath("$.data.snapshot.activeRound.solution.correctOptionIds[0]").value("a"))
            .andExpect(jsonPath("$.data.snapshot.myAnswer.isCorrect").value(true));
    }

    @Test
    void rebuildFromInitialSequenceMatchesStoredSnapshotAndLiveView() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 3);
        String round = openRound(roomId, students, "一致性");
        fixtures.answer(roomId, round, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(1).userId(), List.of("b"), false);
        fixtures.hand(roomId, students.get(2).userId(), 100);
        fixtures.close(roomId, round);
        fixtures.reveal(roomId, round);
        long head = seq(roomId);

        // 此时只有序号 0 的初始快照：重建必须完全依靠事件日志。
        var rebuilt = stateService.replayFromInitial(java.util.UUID.fromString(roomId), head);
        var replayedTeacher = projector.project(rebuilt, teacher, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
        var liveTeacher = liveSnapshots.read(java.util.UUID.fromString(roomId), teacher);
        assertThat(strip(mapper.valueToTree(replayedTeacher))).isEqualTo(strip(mapper.valueToTree(liveTeacher)));

        var replayedStudent = projector.project(rebuilt, students.get(1), teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
        var liveStudent = liveSnapshots.read(java.util.UUID.fromString(roomId), students.get(1));
        assertThat(strip(mapper.valueToTree(replayedStudent))).isEqualTo(strip(mapper.valueToTree(liveStudent)));

        // 生成快照后，回放定位返回的正是同一份状态。
        assertThat(snapshotGenerator.generate(java.util.UUID.fromString(roomId))).isTrue();
        ReplayModels.Snapshot located = replayService.locate(java.util.UUID.fromString(roomId), teacher, Long.toString(head));
        assertThat(located.snapshotSeq()).isEqualTo(Long.toString(head));
        assertThat(strip(mapper.valueToTree(located.snapshot()))).isEqualTo(strip(mapper.valueToTree(liveTeacher)));

        // 快照已覆盖 head，重复生成是空操作。
        assertThat(snapshotGenerator.generate(java.util.UUID.fromString(roomId))).isFalse();
    }

    @Test
    void initialSnapshotHidesJoinCodeAndHasNoActiveRound() throws Exception {
        String roomId = startedRoom();
        member(roomId, student, "JOINED");
        mvc.perform(get(snapshotUrl(roomId, 0)).with(as(student)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.snapshotSeq").value("0"))
            .andExpect(jsonPath("$.data.snapshot.room.joinCode").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$.data.snapshot.throughSeq").value("0"))
            .andExpect(jsonPath("$.data.snapshot.activeRound").value(org.hamcrest.Matchers.nullValue()));
        mvc.perform(get(snapshotUrl(roomId, 0)).with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.snapshot.room.joinCode").value(createRoomCode(roomId)));
    }

    @Test
    void rejectsAheadMalformedAndUnauthorizedReplayRequests() throws Exception {
        String roomId = startedRoom();
        long head = seq(roomId);
        String url = "/api/v1/rooms/" + roomId + "/replay";

        mvc.perform(get(url).with(as(student)))
            .andExpect(status().isForbidden());
        mvc.perform(get(snapshotUrl(roomId, head + 1)).with(as(teacher)))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("CURSOR_AHEAD"));
        mvc.perform(get("/api/v1/rooms/" + roomId + "/replay/snapshot?atSeq=01").with(as(teacher)))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/api/v1/rooms/" + roomId + "/replay/snapshot?atSeq=abc").with(as(teacher)))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/rooms/" + roomId + "/replay/snapshot").with(as(teacher)))
            .andExpect(status().isBadRequest());

        // 被移出者失去回放权；主动离开者仍可回放。
        member(roomId, student, "KICKED");
        mvc.perform(get(url).with(as(student)))
            .andExpect(status().isForbidden());
        member(roomId, otherStudent, "LEFT");
        mvc.perform(get(url).with(as(otherStudent)))
            .andExpect(status().isOk());
    }

    private String openRound(String roomId, List<SessionUser> students, String pointName) {
        String point = fixtures.knowledgePoint(teacher.userId(), pointName);
        String question = fixtures.question(teacher.userId(), point, "回放题目", "2026-01-01 00:00:01");
        String round = fixtures.round(roomId, question, students.stream().map(SessionUser::userId).toList(), null);
        fixtures.open(roomId, round);
        return round;
    }

    private String startedRoom() throws Exception {
        String roomId = createRoom(200).get("roomId").asText();
        write(HttpMethod.POST, "/rooms/" + roomId + "/start", teacher, Map.of("expectedVersion", 1), UUID.randomUUID())
            .andExpect(status().isOk());
        return roomId;
    }

    private List<SessionUser> students(String roomId, int count) {
        var list = new ArrayList<SessionUser>();
        for (int index = 0; index < count; index++) {
            var user = user("STUDENT");
            member(roomId, user, "JOINED");
            list.add(user);
        }
        return list;
    }

    private String snapshotUrl(String roomId, long atSeq) {
        return "/api/v1/rooms/" + roomId + "/replay/snapshot?atSeq=" + atSeq;
    }

    private String createRoomCode(String roomId) {
        return jdbc.queryForObject("SELECT join_code FROM classroom WHERE room_id=?", String.class, roomId);
    }

    /** 回放投影与实时视图只在生成时间上不同；比较时统一去掉该字段。 */
    private JsonNode strip(JsonNode node) {
        if (node.isObject()) {
            ((ObjectNode) node).remove("generatedAt");
            node.forEach(this::strip);
        } else if (node.isArray()) {
            node.forEach(this::strip);
        }
        return node;
    }
}
