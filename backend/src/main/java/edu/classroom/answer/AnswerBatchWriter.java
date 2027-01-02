package edu.classroom.answer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.realtime.application.RateLimitService;
import edu.classroom.shared.api.BusinessException;
import edu.classroom.shared.idempotency.CanonicalJson;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import static edu.classroom.answer.AnswerIngress.*;
import static edu.classroom.answer.AnswerModels.*;

/** 仅合并不同学生在同一开放轮次的首次有效提交。每人独立回执和事件，整批一起提交或回滚。 */
@Service
public class AnswerBatchWriter {
    private final ClassroomWriter writer;
    private final RoundRepository rounds;
    private final RateLimitService limits;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AnswerBatchWriter(ClassroomWriter writer, RoundRepository rounds, RateLimitService limits,
                             JdbcTemplate jdbc, ObjectMapper mapper) {
        this.writer = writer;
        this.rounds = rounds;
        this.limits = limits;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch write(Round target, List<Entry> requests) {
        var roomId = target.roomId();
        var roundId = target.roundId();
        // 重复用户全部回到单条路径，避免一个批次中两次使用同一资格或键。
        var unique = new HashMap<String, Entry>();
        var repeated = new HashSet<String>();
        for (var request : requests) {
            String id = request.user().userId();
            if (unique.putIfAbsent(id, request) != null) repeated.add(id);
        }
        if (unique.size() - repeated.size() < 2) return Batch.EMPTY;

        var position = writer.lockPosition(roomId);
        var row = rounds.maybeFind(roomId, roundId).orElse(null);
        if (row == null || !"OPEN".equals(row.state()) || row.deadlineAt() == null
                || !position.now().isBefore(row.deadlineAt())) return Batch.EMPTY;

        // 与成员变动、轮次截止、单条提交持有同一课堂锁。已有答案即走原有幂等检查。
        var eligible = new HashSet<>(jdbc.queryForList("""
                SELECT e.user_id FROM round_eligibility e
                JOIN membership m ON m.user_id=e.user_id AND m.room_id=? AND m.state='JOINED'
                LEFT JOIN answer a ON a.room_id=m.room_id AND a.round_id=e.round_id AND a.user_id=e.user_id
                WHERE e.round_id=? AND a.answer_id IS NULL
                """, String.class, roomId.toString(), roundId.toString()));
        var answers = new ArrayList<Object>();
        var events = new ArrayList<Object>();
        var outbox = new ArrayList<Object>();
        var receipts = new ArrayList<Object>();
        Map<Entry, Submitted> results = new HashMap<>();
        var time = Timestamp.from(position.now());
        String path = "/api/v1/rooms/" + roomId + "/rounds/" + roundId + "/answers";
        var valid = new LinkedHashMap<Entry, List<String>>();
        for (var entry : requests) {
            String userId = entry.user().userId();
            if (!"STUDENT".equals(entry.user().role()) || repeated.contains(userId) || !eligible.contains(userId)) continue;
            List<String> selected;
            try {
                selected = AnswerService.normalize(entry.input().selectedOptionIds());
                AnswerService.validate(selected, row);
            } catch (BusinessException invalid) {
                continue;
            }
            valid.put(entry, selected);
        }
        var denied = limits.acquireAnswers(valid.keySet().stream().map(e -> e.user().userId()).toList());
        long seq = position.lastSeq();
        for (var candidate : valid.entrySet()) {
            var entry = candidate.getKey();
            var selected = candidate.getValue();
            String userId = entry.user().userId();
            if (denied.containsKey(userId)) continue;
            seq = Math.incrementExact(seq);
            var answerId = UUID.randomUUID();
            String eventId = UUID.randomUUID().toString();
            boolean correct = Grading.correct(selected, row.correctOptionIds());
            var stored = new AnswerRepository.Stored(answerId.toString(), roomId.toString(), roundId.toString(),
                    userId, selected, correct, position.now(), seq);
            var result = mapper.valueToTree(AnswerRepository.view(stored, null));
            String hash = CanonicalJson.sha256(mapper.valueToTree(new Submit(selected)));
            Collections.addAll(answers, stored.answerId(), stored.roomId(), stored.roundId(), userId, json(selected), correct, time, seq);
            Collections.addAll(events, eventId, stored.roomId(), seq,
                    json(Map.of("userId", userId, "answer", AnswerRepository.view(stored, correct))), time, entry.traceId());
            outbox.add(eventId);
            Collections.addAll(receipts, userId, path, entry.key().toString(), hash, json(result));
            results.put(entry, new Submitted(new IdempotencyExecutor.Result(result, false), false));
        }

        int size = results.size();
        if (size == 0) return new Batch(results, denied);
        jdbc.update("UPDATE classroom_writer SET last_seq=? WHERE room_id=?", seq, roomId.toString());
        insert("answer(answer_id,room_id,round_id,user_id,selected_option_ids,is_correct,accepted_at,room_seq)",
                "(?,?,?,?,?,?,?,?)", size, answers);
        insert("room_event(event_id,room_id,room_seq,event_type,payload,schema_version,occurred_at,trace_id)",
                "(?,?,?,'ANSWER_ACCEPTED',?,1,?,?)", size, events);
        insert("outbox(event_id,status,attempts,next_attempt_at)",
                "(?,'PENDING',0,CURRENT_TIMESTAMP(3))", size, outbox);
        insert("idempotency_record(user_id,http_method,resource_path,idempotency_key,request_hash,response_json,expires_at)",
                "(?,'POST',?,?,?,?,DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 7 DAY))", size, receipts);
        return new Batch(results, denied);
    }

    private void insert(String table, String tuple, int size, List<Object> args) {
        jdbc.update("INSERT INTO " + table + " VALUES " + String.join(",", Collections.nCopies(size, tuple)), args.toArray());
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalStateException(error); }
    }
}
