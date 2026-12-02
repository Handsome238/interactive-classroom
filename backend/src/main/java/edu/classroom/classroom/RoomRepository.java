package edu.classroom.classroom;

import edu.classroom.identity.SessionUser;
import edu.classroom.shared.api.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static edu.classroom.classroom.RoomModels.*;

@Repository
public class RoomRepository {
    private final JdbcTemplate jdbc;
    private final PageCursor cursors;

    public RoomRepository(JdbcTemplate jdbc, PageCursor cursors) { this.jdbc = jdbc; this.cursors = cursors; }

    public Room find(UUID roomId) {
        return jdbc.query("SELECT * FROM classroom WHERE room_id=?", this::room, roomId.toString())
            .stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.ROOM_NOT_FOUND));
    }

    public Instant now() { return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", (r, n) -> r.getTimestamp(1).toInstant()); }

    public int joinedCount(UUID roomId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM membership WHERE room_id=? AND state='JOINED'", Integer.class, roomId.toString());
    }

    public Page<Room> list(SessionUser user, String cursor, int limit, State state) {
        String scope = "rooms:" + user.userId() + ":" + (state == null ? "ALL" : state);
        var position = cursors.decode(cursor, scope);
        var args = new ArrayList<Object>();
        StringBuilder sql = new StringBuilder("SELECT c.* FROM classroom c WHERE ");
        if (user.role().equals("TEACHER")) sql.append("c.owner_id=?");
        else sql.append("EXISTS (SELECT 1 FROM membership m WHERE m.room_id=c.room_id AND m.user_id=? AND m.state IN ('JOINED','LEFT'))");
        args.add(user.userId());
        if (state != null) { sql.append(" AND c.state=?"); args.add(state.name()); }
        if (position != null) {
            sql.append(" AND (c.created_at<? OR (c.created_at=? AND c.room_id<?))");
            args.add(Timestamp.from(position.at())); args.add(Timestamp.from(position.at())); args.add(position.id().toString());
        }
        sql.append(" ORDER BY c.created_at DESC,c.room_id DESC LIMIT ?"); args.add(limit + 1);
        var rows = jdbc.query(sql.toString(), this::room, args.toArray());
        boolean more = rows.size() > limit;
        var items = rows.stream().limit(limit).map(room -> room.forUser(user)).toList();
        var last = items.isEmpty() ? null : items.get(items.size() - 1);
        return new Page<>(items, more ? cursors.encode(scope, last.createdAt(), last.roomId()) : null);
    }

    private Room room(ResultSet row, int index) throws SQLException {
        var ended = row.getTimestamp("ended_at");
        return new Room(UUID.fromString(row.getString("room_id")), row.getString("title"), UUID.fromString(row.getString("owner_id")),
            State.valueOf(row.getString("state")), row.getInt("version"), row.getInt("capacity"), row.getString("join_code"),
            row.getTimestamp("created_at").toInstant(), ended == null ? null : ended.toInstant());
    }
}
