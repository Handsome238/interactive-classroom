package edu.classroom.classroom;

import edu.classroom.identity.SessionUser;
import edu.classroom.shared.api.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static edu.classroom.classroom.RoomModels.*;

@Repository
public class MemberRepository {
    private final JdbcTemplate jdbc;
    private final PageCursor cursors;
    private final RoomPresence presence;
    public MemberRepository(JdbcTemplate jdbc, PageCursor cursors, RoomPresence presence) {
        this.jdbc = jdbc; this.cursors = cursors; this.presence = presence;
    }

    public String state(UUID roomId, String userId) {
        return jdbc.query("SELECT state FROM membership WHERE room_id=? AND user_id=?", (r,n) -> r.getString(1), roomId.toString(), userId)
            .stream().findFirst().orElse(null);
    }

    public Member find(UUID roomId, String userId, Instant now) {
        var members = query("SELECT m.*,u.display_name,u.role FROM membership m JOIN app_user u ON u.user_id=m.user_id WHERE m.room_id=? AND m.user_id=?",
            new Object[]{roomId.toString(), userId}, now);
        if (members.isEmpty()) throw new BusinessException(ErrorCode.MEMBER_NOT_FOUND);
        return observed(roomId, members, now).get(0);
    }

    public Page<Member> list(UUID roomId, String cursor, int limit, Instant now) {
        String scope = "members:" + roomId;
        var position = cursors.decode(cursor, scope);
        var args = new ArrayList<Object>(); args.add(roomId.toString());
        String sql = "SELECT m.*,u.display_name,u.role FROM membership m JOIN app_user u ON u.user_id=m.user_id WHERE m.room_id=?";
        if (position != null) {
            sql += " AND (m.joined_at>? OR (m.joined_at=? AND m.user_id>?))";
            args.add(Timestamp.from(position.at())); args.add(Timestamp.from(position.at())); args.add(position.id().toString());
        }
        sql += " ORDER BY m.joined_at,m.user_id LIMIT ?"; args.add(limit + 1);
        var rows = query(sql, args.toArray(), now);
        boolean more = rows.size() > limit;
        var items = observed(roomId, rows.stream().limit(limit).toList(), now);
        var last = items.isEmpty() ? null : items.get(items.size() - 1);
        return new Page<>(items, more ? cursors.encode(scope, last.joinedAt(), UUID.fromString(last.user().userId())) : null);
    }

    private List<Member> query(String sql, Object[] args, Instant now) {
        return jdbc.query(sql, (r,n) -> new Member(new SessionUser(r.getString("user_id"), r.getString("display_name"), r.getString("role")),
            r.getString("state"), false, now, r.getTimestamp("joined_at").toInstant()), args);
    }

    private List<Member> observed(UUID roomId, List<Member> rows, Instant now) {
        var online = presence.online(roomId, rows.stream().filter(m -> m.membershipState().equals("JOINED")).map(m -> m.user().userId()).toList(), now);
        return rows.stream().map(m -> new Member(m.user(), m.membershipState(),
            m.membershipState().equals("JOINED") && online.getOrDefault(m.user().userId(), false), now, m.joinedAt())).toList();
    }
}
