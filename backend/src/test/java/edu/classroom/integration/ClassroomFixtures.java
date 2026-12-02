package edu.classroom.integration;

import edu.classroom.identity.SessionUser;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** B/D/G 尚未接入 HTTP 前，用契约中的真实表建立联调数据，不注册替代业务接口。 */
final class ClassroomFixtures {
    private ClassroomFixtures() {}
    static String round(JdbcTemplate jdbc, String roomId, SessionUser teacher, String state, SessionUser... students) {
        String knowledge = UUID.randomUUID().toString(), question = UUID.randomUUID().toString(), round = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO knowledge_point(knowledge_point_id,owner_id,name) VALUES(?,?,?)", knowledge, teacher.userId(), knowledge);
        jdbc.update("INSERT INTO question(question_id,owner_id,latest_version) VALUES(?,?,1)", question, teacher.userId());
        jdbc.update("INSERT INTO question_version(question_id,version,knowledge_point_id,question_type,stem,options_json,correct_option_ids,explanation) VALUES(?,1,?,'SINGLE','测试题目',?,?,?)",
            question, knowledge, "[{\"optionId\":\"a\",\"text\":\"第一项\"},{\"optionId\":\"b\",\"text\":\"第二项\"}]", "[\"a\"]", "公布前只允许教师查看");
        jdbc.update("INSERT INTO question_round(round_id,room_id,question_id,question_version,state,version,duration_seconds,shuffle_options,eligible_count,opened_at,deadline_at) VALUES(?,?,?,1,?,2,60,TRUE,?,CURRENT_TIMESTAMP(3),DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL 60 SECOND))",
            round, roomId, question, state, students.length);
        for (var student : students) jdbc.update("INSERT INTO round_eligibility(round_id,user_id,option_order) VALUES(?,?,?)", round, student.userId(), "[\"b\",\"a\"]");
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
