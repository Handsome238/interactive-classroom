package edu.classroom.classroom;

import edu.classroom.identity.SessionUser;
import edu.classroom.interaction.InteractionViews;
import edu.classroom.question.RoundViews;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class RoomSnapshotService {
    public record Snapshot(RoomModels.Room room, String throughSeq, RoundViews.Round activeRound, RoundViews.Answer myAnswer,
                           RoundViews.Statistics statistics, List<InteractionViews.Hand> hands, InteractionViews.Call activeCall,
                           List<InteractionViews.Message> recentMessages, Instant generatedAt) {}
    private final JdbcTemplate jdbc;
    private final RoomAccess access;
    private final RoomRepository rooms;
    private final RoundViews rounds;
    private final InteractionViews interactions;
    public RoomSnapshotService(JdbcTemplate jdbc, RoomAccess access, RoomRepository rooms, RoundViews rounds, InteractionViews interactions) {
        this.jdbc = jdbc; this.access = access; this.rooms = rooms; this.rounds = rounds; this.interactions = interactions;
    }

    /** 全部是同一 REPEATABLE READ 事务的普通一致性读；禁止在其中混入 FOR UPDATE、Redis 统计或另一条事务。 */
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Snapshot read(UUID roomId, SessionUser user) {
        access.requireMember(roomId, user, false);
        String through = jdbc.queryForObject("SELECT last_seq FROM classroom_writer WHERE room_id=?", String.class, roomId.toString());
        var room = rooms.find(roomId).forUser(user);
        var generatedAt = rooms.now();
        boolean teacher = user.role().equals("TEACHER");
        var round = rounds.latestPublished(roomId, user.userId(), teacher, through, generatedAt);
        return new Snapshot(room, through, round.activeRound(), round.myAnswer(), round.statistics(),
            interactions.hands(roomId, user.userId(), teacher), interactions.activeCall(roomId, user.userId()),
            interactions.recentMessages(roomId, user.userId()), generatedAt);
    }
}
