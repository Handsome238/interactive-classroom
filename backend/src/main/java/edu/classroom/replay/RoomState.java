package edu.classroom.replay;

import edu.classroom.classroom.RoomModels;
import edu.classroom.interaction.InteractionViews;
import edu.classroom.question.RoundViews;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/**
 * 历史快照与回放共用的内部完整状态：保存所有合法用户视图所需的事实，出站时再按访问者裁剪。
 * 字段名是 room_snapshot.state_json 的一部分，修改时同步迁移与测试。
 */
public class RoomState {
    public static final String FORMAT = "internal-v1";

    public String format = FORMAT;
    public long throughSeq;
    public RoomModels.Room room;
    /** 按创建事件顺序保存，activeRoundId 指向最后一条 ROUND_OPENED。 */
    public LinkedHashMap<String, RoundViews.Round> rounds = new LinkedHashMap<>();
    public String activeRoundId;
    public ArrayList<AnswerEntry> answers = new ArrayList<>();
    public LinkedHashMap<String, HandEntry> hands = new LinkedHashMap<>();
    /** CALL_CHANGED 每次把通话移动到末位，末位即最近一次状态。 */
    public LinkedHashMap<String, InteractionViews.Call> calls = new LinkedHashMap<>();
    public ArrayList<InteractionViews.Message> messages = new ArrayList<>();
    public Instant generatedAt;

    public record AnswerEntry(String userId, RoundViews.Answer answer) {}

    public record HandEntry(String userId, String state, Instant raisedAt, String queueSeq) {}
}
