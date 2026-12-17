package edu.classroom.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.classroom.classroom.RoomSnapshotService;
import edu.classroom.identity.SessionUser;
import edu.classroom.replay.ReplaySnapshotService;
import edu.classroom.replay.RoomStateProjector;
import edu.classroom.replay.RoomStateService;
import edu.classroom.shared.event.EventAppender;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.time.Instant;
import java.util.*;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * 联调清单 G 的 P1（可复查的回放样例）：
 * 固定课堂里取开题、提交、举手、点名、文字、公布前后几个序号，
 * 分别用「序号 0 + 全部事件」和「最近快照 + 后续事件」重建，核对同一时刻的题目、答案数、队列与文字。
 * 另附一组可手算的二次测验配对数据。
 */
class ReplaySampleIT extends ClassroomIntegrationSupport {
    @Autowired EventAppender eventAppender;
    @Autowired ClassroomWriter classroomWriter;
    @Autowired ReplaySnapshotService snapshotGenerator;
    @Autowired RoomStateService stateService;
    @Autowired RoomStateProjector projector;
    @Autowired RoomSnapshotService liveSnapshots;
    private ReplayFixtures fixtures;

    @BeforeEach
    void fixtures() {
        fixtures = new ReplayFixtures(jdbc, mapper, transactions, classroomWriter, eventAppender);
    }

    @Test
    void namedCheckpointsMatchFromInitialAndFromNearestSnapshot() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 3);
        String point = fixtures.knowledgePoint(teacher.userId(), "回放样例");
        String question = fixtures.question(teacher.userId(), point, "事务提交后何时返回成功", "2026-01-01 00:00:01");
        String round = fixtures.round(roomId, question, ids(students), null);

        fixtures.open(roomId, round);
        long openedSeq = seq(roomId);
        fixtures.answer(roomId, round, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, round, students.get(1).userId(), List.of("b"), false);
        long answeredSeq = seq(roomId);
        String handId = fixtures.hand(roomId, students.get(2).userId(), 5);
        long handSeq = seq(roomId);
        assertThat(snapshotGenerator.generate(UUID.fromString(roomId))).isTrue(); // 快照 5：点名之前
        String callId = fixtures.callInvite(roomId, teacher.userId(), students.get(2).userId(), handId);
        long invitedSeq = seq(roomId);
        fixtures.callAccept(roomId, callId);
        fixtures.callText(roomId, callId, teacher.userId(), "请说说你的思路");
        long textSeq = seq(roomId);
        fixtures.close(roomId, round);
        long closedSeq = seq(roomId);
        fixtures.reveal(roomId, round);
        long revealedSeq = seq(roomId);
        assertThat(snapshotGenerator.generate(UUID.fromString(roomId))).isTrue(); // 快照 10：公布后

        var checkpoints = List.of(
            new Checkpoint("开题", openedSeq), new Checkpoint("提交", answeredSeq), new Checkpoint("举手", handSeq),
            new Checkpoint("点名", invitedSeq), new Checkpoint("文字", textSeq), new Checkpoint("公布前", closedSeq),
            new Checkpoint("公布后", revealedSeq));
        assertThat(checkpoints).extracting(Checkpoint::label).containsExactly(
            "开题", "提交", "举手", "点名", "文字", "公布前", "公布后");

        // 两条重建路径在每个检查点必须给出同一时刻的同一状态（教师与学生两个视角）。
        for (var checkpoint : checkpoints) {
            var fromInitial = stateService.replayFromInitial(UUID.fromString(roomId), checkpoint.atSeq());
            var fromSnapshot = stateService.stateAt(UUID.fromString(roomId), checkpoint.atSeq());
            for (var viewer : List.of(teacher, students.get(0))) {
                var left = projector.project(fromInitial, viewer, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
                var right = projector.project(fromSnapshot, viewer, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
                assertThat(strip(mapper.valueToTree(left)))
                    .as("%s / %s 的两种重建方式不一致", checkpoint.label(), viewer.userId())
                    .isEqualTo(strip(mapper.valueToTree(right)));
            }
        }

        var teacherAtOpened = teacherView(roomId, openedSeq);
        assertThat(teacherAtOpened.activeRound().state()).isEqualTo("OPEN");
        assertThat(teacherAtOpened.statistics().submittedCount()).isZero();
        assertThat(teacherAtOpened.hands()).isEmpty();

        var teacherAtAnswered = teacherView(roomId, answeredSeq);
        assertThat(teacherAtAnswered.statistics().submittedCount()).isEqualTo(2);
        assertThat(teacherAtAnswered.statistics().correctCount()).isEqualTo(1);
        var studentAtAnswered = studentView(roomId, answeredSeq, students.get(0));
        assertThat(studentAtAnswered.activeRound().solution()).isNull();
        assertThat(studentAtAnswered.myAnswer().isCorrect()).isNull();

        var teacherAtHand = teacherView(roomId, handSeq);
        assertThat(teacherAtHand.hands()).extracting(hand -> hand.handId()).containsExactly(handId);
        assertThat(teacherAtHand.activeCall()).isNull();

        var teacherAtInvited = teacherView(roomId, invitedSeq);
        assertThat(teacherAtInvited.hands()).isEmpty(); // 点名后离开等待队列
        assertThat(teacherAtInvited.activeCall().state()).isEqualTo("INVITED");
        assertThat(teacherAtInvited.activeCall().handId()).isEqualTo(handId);

        var teacherAtText = teacherView(roomId, textSeq);
        assertThat(teacherAtText.recentMessages()).extracting(message -> message.text()).containsExactly("请说说你的思路");

        var teacherAtClosed = teacherView(roomId, closedSeq);
        assertThat(teacherAtClosed.activeRound().state()).isEqualTo("CLOSED");
        assertThat(teacherAtClosed.activeRound().solution()).isNotNull();
        var studentAtClosed = studentView(roomId, closedSeq, students.get(0));
        assertThat(studentAtClosed.activeRound().solution()).isNull();
        assertThat(studentAtClosed.myAnswer().isCorrect()).isNull();

        var teacherAtRevealed = teacherView(roomId, revealedSeq);
        var studentAtRevealed = studentView(roomId, revealedSeq, students.get(0));
        assertThat(studentAtRevealed.activeRound().solution().correctOptionIds()).containsExactly("a");
        assertThat(studentAtRevealed.myAnswer().isCorrect()).isTrue();
        // 公布后的重建结果还要与 API-22 的实时视图一致（去掉生成时间）。
        assertThat(strip(mapper.valueToTree(teacherAtRevealed)))
            .isEqualTo(strip(mapper.valueToTree(liveSnapshots.read(UUID.fromString(roomId), teacher))));
        assertThat(strip(mapper.valueToTree(studentAtRevealed)))
            .isEqualTo(strip(mapper.valueToTree(liveSnapshots.read(UUID.fromString(roomId), students.get(0)))));
        // 最终课堂上序号 1..10 各有其事件，共 10 个。
        assertThat(revealedSeq).isEqualTo(10);
    }

    @Test
    void retestPairingIsHandCheckable() throws Exception {
        String roomId = startedRoom();
        var students = students(roomId, 4);
        String point = fixtures.knowledgePoint(teacher.userId(), "幂等键");
        String sourceQuestion = fixtures.question(teacher.userId(), point, "原题：重复提交如何判定", "2026-01-01 00:00:01");
        String source = fixtures.round(roomId, sourceQuestion, ids(students.subList(0, 3)), null);
        fixtures.open(roomId, source);
        fixtures.answer(roomId, source, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, source, students.get(1).userId(), List.of("a"), true);
        fixtures.answer(roomId, source, students.get(2).userId(), List.of("b"), false);
        fixtures.close(roomId, source);
        fixtures.reveal(roomId, source);

        String retestQuestion = fixtures.question(teacher.userId(), point, "新题：同一请求键的语义", "2026-01-01 00:00:02");
        String retest = fixtures.round(roomId, retestQuestion, ids(students), source);
        fixtures.open(roomId, retest);
        fixtures.answer(roomId, retest, students.get(0).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(1).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(2).userId(), List.of("a"), true);
        fixtures.answer(roomId, retest, students.get(3).userId(), List.of("b"), false);
        fixtures.close(roomId, retest);
        fixtures.reveal(roomId, retest);

        // 配对只取两轮都作答的 3 人：原题 2/3，二测 3/3，变化 +33.3 个百分点；只答二测的第 4 人不计入。
        mvc.perform(get("/api/v1/rooms/" + roomId + "/rounds/" + retest + "/comparison").with(as(teacher)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.sourceRoundId").value(source))
            .andExpect(jsonPath("$.data.retestRoundId").value(retest))
            .andExpect(jsonPath("$.data.matchedCount").value(3))
            .andExpect(jsonPath("$.data.beforeRate").value(Matchers.closeTo(2.0 / 3, 0.0001)))
            .andExpect(jsonPath("$.data.afterRate").value(1.0))
            .andExpect(jsonPath("$.data.changePercentagePoints").value(Matchers.closeTo(33.3, 0.05)))
            .andExpect(jsonPath("$.data.interpretation").value(Matchers.containsString("3名学生两次均作答")));
    }

    private record Checkpoint(String label, long atSeq) {}

    private RoomSnapshotService.Snapshot teacherView(String roomId, long atSeq) {
        var state = stateService.stateAt(UUID.fromString(roomId), atSeq);
        return projector.project(state, teacher, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
    }

    private RoomSnapshotService.Snapshot studentView(String roomId, long atSeq, SessionUser student) {
        var state = stateService.stateAt(UUID.fromString(roomId), atSeq);
        return projector.project(state, student, teacher.userId(), Instant.parse("2026-01-01T00:00:00Z"));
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

    private List<String> ids(List<SessionUser> users) {
        return users.stream().map(SessionUser::userId).toList();
    }

    /** 两种投影只在生成时间上不同；比较时统一去掉该字段。 */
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
