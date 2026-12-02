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
    public DemoAccountSeeder(JdbcTemplate jdbc,PasswordEncoder encoder,@Value("${app.seed.teacher-password}") String teacher,@Value("${app.seed.student-password}") String student) {
        this.jdbc=jdbc;this.encoder=encoder;this.teacher=teacher;this.student=student;
    }
    @Override public void run(ApplicationArguments args) {
        if(teacher.length()<12 || student.length()<12) throw new IllegalStateException("Seed passwords must contain at least 12 characters");
        seed("teacher01","教师示例","TEACHER",teacher); seed("student01","学生示例","STUDENT",student);
    }
    private void seed(String name,String display,String role,String password) {
        // 双实例同时启动安全；已存在账号不重置密码。
        jdbc.update("INSERT INTO app_user(user_id,username,display_name,role,password_hash,enabled) VALUES(?,?,?,?,?,TRUE) ON DUPLICATE KEY UPDATE username=username",
            UUID.randomUUID().toString(),name,display,role,encoder.encode(password));
    }
}
