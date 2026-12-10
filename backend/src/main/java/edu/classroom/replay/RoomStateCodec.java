package edu.classroom.replay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.classroom.RoomModels;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * 读取 room_snapshot.state_json。序号 0 的初始快照由课堂创建事务写入，
 * 它的字段是当前视图形状（room/activeRound/...），因此按“只有 room 的空历史状态”解释。
 */
@Component
public class RoomStateCodec {
    private final ObjectMapper mapper;

    public RoomStateCodec(ObjectMapper mapper) {
        // 快照是内部格式，允许后续版本新增字段而不让旧行无法读取。
        this.mapper = mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public String write(RoomState state) {
        try {
            return mapper.writeValueAsString(state);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Room state must be serializable", e);
        }
    }

    public RoomState read(String json) {
        try {
            JsonNode node = mapper.readTree(json);
            if (node.path("format").asText().equals(RoomState.FORMAT)) return mapper.treeToValue(node, RoomState.class);
            // A 的序号 0 快照：只保存创建时的课堂，不含历史事件状态。
            var state = new RoomState();
            state.throughSeq = 0;
            state.room = mapper.treeToValue(node.path("room"), RoomModels.Room.class);
            JsonNode generatedAt = node.path("generatedAt");
            state.generatedAt = generatedAt.isTextual() ? Instant.parse(generatedAt.asText()) : null;
            return state;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored room snapshot is not readable", e);
        }
    }
}
