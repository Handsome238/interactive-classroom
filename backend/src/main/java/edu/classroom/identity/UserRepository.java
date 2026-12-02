package edu.classroom.identity;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
@Repository
public class UserRepository {
    public record Account(SessionUser user,String passwordHash) {}
    private final JdbcTemplate jdbc;
    public UserRepository(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public Optional<Account> findByUsername(String username) {
        return jdbc.query("SELECT user_id, display_name, role, password_hash FROM app_user WHERE username=? AND enabled=TRUE",
            (r,n)->new Account(new SessionUser(r.getString(1),r.getString(2),r.getString(3)),r.getString(4)),username).stream().findFirst();
    }
}
