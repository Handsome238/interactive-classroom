package edu.classroom.integration;

import edu.classroom.identity.SessionUser;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** B/D/G 尚未接入 HTTP 前，用契约中的真实表建立联调数据，不注册替代业务接口。 */
final class ClassroomFixtures {
    private ClassroomFixtures() {}
    static String round(JdbcTemplate jdbc, String roomId, SessionUser teacher, String state, SessionUser... students) {
        return round(jdbc, roomId, teacher, state, UUID.randomUUID(), students);
    }
    static String round(JdbcTemplate jdbc, String roomId, SessionUser teacher, String state, UUID roundId, SessionUser... students) {
        String knowledge = UUID.randomUUID().toString(), question = UUID.randomUUID().toString(), round = roundId.toString();
        jdbc.update("INSERT INTO knowledge_point(knowledge_point_id,owner_id,name) VALUES(?,?,?)", knowledge, teacher.userId(), knowledge);
        jdbc.update("INSERT INTO question(question_id,owner_id,latest_version) VALUES(?,?,1)", question, teacher.userId());
        jdbc.update("INSERT INTO question_version(question_id,version,knowledge_point_id,question_type,stem,options_json,correct_option_ids,explanation) VALUES(?,1,?,'SINGLE','测试题目',?,?,?)",
            question, knowledge, "[{\"optionId\":\"a\",\"text\":\"第一项\"},{\"optionId\":\"b\",\"text\":\"第二项\"}]", "[\"a\"]", "公布前只允许教师查看");
        jdbc.update("INSERT INTO question_round(round_id,room_id,question_id,question_version,state,version,duration_seconds,shuffle_options,eligible_count,opened_at,deadline_at) VALUES(?,?,?,1,?,2,60,TRUE,?,CURRENT_TIMESTAMP(3),DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL 60 SECOND))",
            round, roomId, question, state, students.length);
        for (var student : students) jdbc.update("INSERT INTO round_eligibility(round_id,user_id,option_order) VALUES(?,?,?)", round, student.userId(), "[\"b\",\"a\"]");
        if (!state.equals("DRAFT")) {
            String event = UUID.randomUUID().toString();
            jdbc.update("UPDATE classroom_writer SET last_seq=last_seq+1 WHERE room_id=?", roomId);
            jdbc.update("""
                INSERT INTO room_event(event_id,room_id,room_seq,event_type,payload,occurred_at,trace_id)
                SELECT ?,r.room_id,w.last_seq,'ROUND_OPENED',JSON_OBJECT('round',JSON_OBJECT(
                    'roundId',r.round_id,'roomId',r.room_id,'questionId',r.question_id,'questionVersion',r.question_version,
                    'state','OPEN','version',2,'type',v.question_type,'stem',v.stem,'options',v.options_json,
                    'knowledgePointId',v.knowledge_point_id,'durationSeconds',r.duration_seconds,
                    'openedAt',DATE_FORMAT(r.opened_at,'%Y-%m-%dT%H:%i:%s.%fZ'),
                    'deadlineAt',DATE_FORMAT(r.deadline_at,'%Y-%m-%dT%H:%i:%s.%fZ'),
                    'eligibleCount',r.eligible_count,'eligible',CAST('false' AS JSON),
                    'solution',JSON_OBJECT('correctOptionIds',v.correct_option_ids,'explanation',v.explanation),
                    'sourceRoundId',r.source_round_id)),CURRENT_TIMESTAMP(3),?
                FROM question_round r JOIN question_version v ON v.question_id=r.question_id AND v.version=r.question_version
                JOIN classroom_writer w ON w.room_id=r.room_id WHERE r.round_id=?
                """, event, UUID.randomUUID().toString(), round);
            jdbc.update("INSERT INTO outbox(event_id,next_attempt_at) VALUES(?,CURRENT_TIMESTAMP(3))", event);
        }
        return round;
    }
    static String hand(JdbcTemplate jdbc, String roomId, SessionUser student, String state, long seq) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO hand_raise(hand_id,room_id,user_id,state,queue_seq,raised_at) VALUES(?,?,?,?,?,CURRENT_TIMESTAMP(3))", id, roomId, student.userId(), state, seq);
        return id;
    }
    static String call(JdbcTemplate jdbc, String roomId, SessionUser teacher, SessionUser student, String handId) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO voice_call(call_id,room_id,teacher_id,student_id,hand_id,state,expires_at) VALUES(?,?,?,?,?,'ACTIVE',CURRENT_TIMESTAMP(3))", id, roomId, teacher.userId(), student.userId(), handId);
        return id;
    }
}
