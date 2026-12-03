package edu.classroom.realtime.application;

import edu.classroom.realtime.RealtimeDatabase;
import edu.classroom.realtime.persistence.RoomSequenceRepository;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MissingEventReconcilerTest {
    @Test
    void reconcilesOnlyActiveRoomsWhenWriterSequenceAdvances() {
        var db = new RealtimeDatabase();
        String inactive = UUID.randomUUID().toString();
        db.createRoom(inactive, 100);
        var dispatcher = new RoomWakeupDispatcher();
        var observed = new ArrayList<String>();
        var subscription = dispatcher.register(db.roomId, observed::add);
        var sequences = spy(new RoomSequenceRepository(db.jdbc));
        var reconciler = new MissingEventReconciler(dispatcher, sequences);
        reconciler.reconcileOnce();
        assertThat(observed).isEmpty();
        db.jdbc.update("UPDATE classroom_writer SET last_seq = 9007199254740993 WHERE room_id = ?", db.roomId);
        reconciler.reconcileOnce();
        reconciler.reconcileOnce();
        assertThat(observed).containsExactly("9007199254740993");
        assertThat(dispatcher.activeRooms()).containsOnlyKeys(db.roomId).containsEntry(db.roomId, "9007199254740993");
        var laterSubscriber = new ArrayList<String>();
        var laterSubscription = dispatcher.register(db.roomId, laterSubscriber::add);
        assertThat(laterSubscriber).containsExactly("9007199254740993");
        subscription.close();
        assertThat(dispatcher.activeRooms()).containsKey(db.roomId);
        laterSubscription.close();
        laterSubscription.close();
        assertThat(dispatcher.activeRooms()).isEmpty();
        clearInvocations(sequences);
        reconciler.reconcileOnce();
        verifyNoInteractions(sequences);
    }

    @Test
    void callbackFailureRemainsEligibleForTheNextReconciliation() {
        var db = new RealtimeDatabase();
        var dispatcher = new RoomWakeupDispatcher();
        var fail = new AtomicBoolean(true);
        var observed = new ArrayList<String>();
        dispatcher.register(db.roomId, seq -> {
            if (fail.getAndSet(false)) {
                throw new IllegalStateException("temporary callback failure");
            }
            observed.add(seq);
        });
        var reconciler = new MissingEventReconciler(dispatcher, new RoomSequenceRepository(db.jdbc));
        db.jdbc.update("UPDATE classroom_writer SET last_seq = 7 WHERE room_id = ?", db.roomId);
        reconciler.reconcileOnce();
        assertThat(dispatcher.activeRooms()).containsEntry(db.roomId, "0");
        reconciler.reconcileOnce();
        assertThat(observed).containsExactly("7");
        assertThat(dispatcher.activeRooms()).containsEntry(db.roomId, "7");
    }
}
