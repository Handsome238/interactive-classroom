package edu.classroom.identity;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
@Component @ConditionalOnProperty(name="app.seed.enabled",havingValue="true")
public class DemoAccountSeeder implements ApplicationRunner {
    private final JdbcTemplate jdbc;private final PasswordEncoder encoder;private final String teacher,student;
    private final int studentCount;
    public DemoAccountSeeder(JdbcTemplate jdbc,PasswordEncoder encoder,@Value("${app.seed.teacher-password}") String teacher,
                             @Value("${app.seed.student-password}") String student,
                             @Value("${app.seed.student-count:1}") int studentCount) {
        this.jdbc=jdbc;this.encoder=encoder;this.teacher=teacher;this.student=student;this.studentCount=Math.max(1,studentCount);
    }
    @Override public void run(ApplicationArguments args) {
        if(teacher.length()<12 || student.length()<12) throw new IllegalStateException("Seed passwords must contain at least 12 characters");
        seed("teacher01","教师示例","TEACHER",teacher);
        // 压测需要 200 名不同学生（作答资格按 user 计）；默认 1 保持既有演示行为。
        for (int i = 1; i <= studentCount; i++) {
            // student01 的显示名沿用既有演示数据，避免影响已有验收记录。
            String display = i == 1 ? "学生示例" : String.format("学生%02d", i);
            seed(String.format("student%02d", i), display, "STUDENT", student);
        }
    }
    private void seed(String name,String display,String role,String password) {
        // 已存在直接跳过：既符合“不重置已有账号密码”，也避免每次启动重算 200 次 BCrypt 拖慢就绪。
        Long existing=jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE username=?",Long.class,name);
        if(existing!=null && existing>0) return;
        // 双实例同时启动安全。
        jdbc.update("INSERT INTO app_user(user_id,username,display_name,role,password_hash,enabled) VALUES(?,?,?,?,?,TRUE) ON DUPLICATE KEY UPDATE username=username",
            UUID.randomUUID().toString(),name,display,role,encoder.encode(password));
    }
}
