package edu.classroom.realtime.persistence;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RoomSequenceRepository {
    private final JdbcTemplate jdbc;

    public RoomSequenceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, String> findLastSequences(Set<String> roomIds) {
        if (roomIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(roomIds.size(), "?"));
        return jdbc.query("SELECT room_id, last_seq FROM classroom_writer WHERE room_id IN (" + placeholders + ")",
                rs -> {
                    var sequences = new HashMap<String, String>();
                    while (rs.next()) {
                        sequences.put(rs.getString("room_id"), rs.getString("last_seq"));
                    }
                    return sequences;
                }, roomIds.toArray());
    }
}
