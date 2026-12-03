package edu.classroom.realtime.application;

import edu.classroom.realtime.domain.GatewaySession;
import edu.classroom.realtime.domain.WireEnvelope;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RealtimeConnectionRegistry {
    private final ConcurrentHashMap<String, Peer> peers = new ConcurrentHashMap<>();

    public RealtimeConnectionRegistry(MeterRegistry meters, @Value("${app.instance-id}") String instanceId) {
        Gauge.builder("classroom_ws_connections", peers, ConcurrentHashMap::size)
                .tag("instance_id", instanceId).register(meters);
    }

    public void register(Peer peer) { peers.put(peer.connectionId(), peer); }
    public void remove(String connectionId) { peers.remove(connectionId); }
    public Collection<Peer> peers() { return List.copyOf(peers.values()); }

    public boolean deliver(String roomId, String userId, WireEnvelope envelope) {
        boolean delivered = false;
        for (var peer : peers()) {
            if (roomId.equals(peer.roomId().get()) && userId.equals(peer.session().user().userId())) {
                peer.send().accept(envelope);
                delivered = true;
            }
        }
        return delivered;
    }

    public record Peer(String connectionId, GatewaySession session, Supplier<String> roomId,
                       Consumer<WireEnvelope> send, IntConsumer close) {
    }
}
