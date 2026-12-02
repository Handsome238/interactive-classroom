package edu.classroom.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.classroom.shared.event.*;
import edu.classroom.shared.idempotency.IdempotencyExecutor;
import edu.classroom.shared.transaction.ClassroomWriter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.utility.DockerImageName;
import static org.assertj.core.api.Assertions.*;

/** integration profile 必须具备 Docker；不静默跳过数据库约束验证。 */
@SpringBootTest @ActiveProfiles("test") @Testcontainers
class DatabaseFoundationIT {
    // Testcontainers 1.x 的仓库名解析不支持 tag 与 digest 同时出现；保留同一摘要即可固定镜像。
    static final DockerImageName MYSQL_IMAGE=DockerImageName.parse("mysql@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00");
    @Container static MySQLContainer<?> mysql=new MySQLContainer<>(MYSQL_IMAGE);
    @DynamicPropertySource static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url",mysql::getJdbcUrl);p.add("spring.datasource.username",mysql::getUsername);p.add("spring.datasource.password",mysql::getPassword);
        p.add("spring.flyway.enabled",()->true);p.add("spring.sql.init.mode",()->"never");p.add("spring.session.jdbc.initialize-schema",()->"never");
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired ClassroomWriter writer;
    @Autowired EventAppender events;
    @Autowired IdempotencyExecutor idempotency;
    @Autowired PlatformTransactionManager manager;
    @Autowired ObjectMapper mapper;
    UUID room,user;
    @BeforeEach void seedRoom() {
        room=UUID.randomUUID();user=UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(user_id,username,display_name,role,password_hash) VALUES(?,?,?,'TEACHER','test-hash')",user.toString(),user.toString(),"教师");
        // 每条测试结束后课堂保留，加入码根据现有行数分配。
        String code=String.format("%06d",jdbc.queryForObject("SELECT COUNT(*)+1 FROM classroom",Integer.class));
        jdbc.update("INSERT INTO classroom(room_id,owner_id,title,join_code,capacity) VALUES(?,?,?, ?,200)",room.toString(),user.toString(),"测试课堂",code);
        jdbc.update("INSERT INTO classroom_writer(room_id) VALUES(?)",room.toString());
    }
    @Test void rollbackRemovesEventOutboxAndSequenceTogether() {
        assertThatThrownBy(()->new TransactionTemplate(manager).execute(status->{
            writer.lock(room);events.append(room,EventType.ROOM_STARTED,Map.of("roomId",room.toString()));throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=?",Long.class,room.toString())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM room_event WHERE room_id=?",Integer.class,room.toString())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox o JOIN room_event e ON e.event_id=o.event_id WHERE e.room_id=?",Integer.class,room.toString())).isZero();
    }
    @Test void concurrentSameKeyCommitsOnlyOneBusinessResult() throws Exception {
        var count=new AtomicInteger();var key=UUID.randomUUID();var pool=Executors.newFixedThreadPool(6);
        try {
            var tasks=new ArrayList<Callable<String>>();
            for(int n=0;n<24;n++) tasks.add(()->new TransactionTemplate(manager).execute(status->{
                writer.lock(room);
                return idempotency.execute(user,"POST","/api/v1/rooms/"+room+"/start",key,mapper.createObjectNode().put("expectedVersion",1),()->{
                    count.incrementAndGet();var event=events.append(room,EventType.ROOM_STARTED,Map.of("roomId",room.toString()));return Map.of("roomSeq",event.roomSeq());
                }).data().get("roomSeq").asText();
            }));
            for(var future:pool.invokeAll(tasks)) assertThat(future.get()).isEqualTo("1");
            assertThat(count.get()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM room_event WHERE room_id=?",Integer.class,room.toString())).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }
    @Test void baselineHasSingleWaitingHandConstraint() {
        jdbc.update("INSERT INTO membership(room_id,user_id,state) VALUES(?,?,'JOINED')",room.toString(),user.toString());
        jdbc.update("INSERT INTO hand_raise(hand_id,room_id,user_id,state,queue_seq,raised_at) VALUES(?,?,?,'WAITING',1,CURRENT_TIMESTAMP(3))",UUID.randomUUID().toString(),room.toString(),user.toString());
        assertThatThrownBy(()->jdbc.update("INSERT INTO hand_raise(hand_id,room_id,user_id,state,queue_seq,raised_at) VALUES(?,?,?,'WAITING',2,CURRENT_TIMESTAMP(3))",UUID.randomUUID().toString(),room.toString(),user.toString()))
            .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }
}
