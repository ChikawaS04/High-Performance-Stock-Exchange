package gateway;

import codec.EventFields;
import codec.OrderEventCodec;
import engine.CommandHandler;
import engine.Sessions;
import event.CapturingExecutionHandler;
import event.ExecutionEventType;
import event.OrderEvent;
import integration.FixMessages;
import integration.JournaledVenue;
import journal.Journal;
import journal.JournalReader;
import journal.RecordingDescriptor;
import model.Prices;
import util.VenueStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The D7 field-copy guard end to end: every {@link OrderEvent} field, from raw FIX bytes through
 * the gateway's copy into the ring slot, the sequencer's SBE encode, the journal, and the engine
 * agent's SBE decode, reaches the engine unchanged, and reads back unchanged from a replay of the
 * recording. The expected value is what the parser produces from the same bytes plus the
 * gateway's receipt stamp, compared by reflection over every field, so a field added to
 * OrderEvent and dropped at any copy point fails here.
 *
 * Session commands never come from FIX (P15-8, D15): they enter through the gateway's session entry
 * point, and the second test drives every session field from there through the same copy points to
 * the engine, through a replay of the recording, and through a restart that recovers by replay.
 */
class JournaledFieldCopyTest {

    private static final long FIRST_STAMP = 1_700_000_000_000_000_000L;
    private static final List<Field> FIELDS = EventFields.instanceFields(OrderEvent.class);

    @TempDir
    Path root;

    /** Every shape a FIX frame can produce: both sides, every tif, absent tif, iceberg, peg, cancel. */
    private static List<byte[]> frames() {
        return List.of(
                FixMessages.limit(1L, '1', "150.25", 100),                 // no tag 59
                FixMessages.limit(2L, '2', "151.00", 200, '1'),            // GTC
                FixMessages.limit(3L, '1', "149.00", 30, '3'),             // IOC
                FixMessages.limit(4L, '2', "152.00", 40, '4'),             // FOK
                FixMessages.iceberg(5L, '2', "153.00", 1_000, 100),         // tag 111
                FixMessages.peg(6L, '1', 25, '1'),                         // 40=P, GTC
                FixMessages.peg(7L, '2', 15, '3'),                         // 40=P, IOC
                FixMessages.cancel(8L, 2L),                                // tag 41
                // Tags a client might try to name an owner with (P24-3): Account, SenderCompID, SenderSubID,
                // Username and a user-defined one. The parser skips them; the gateway's ids stand.
                FixMessages.msg("35=D", "1=1", "49=1", "50=1", "553=1", "5001=1", "11=9", "54=1", "44=148.00",
                        "38=5", "55=ASML"),
                FixMessages.msg("35=F", "1=1", "49=1", "50=1", "11=10", "41=9"));
    }

    /** A distinct owner per frame, never the house's and never a default. */
    private static long participant(int i) { return 1_001L + i; }

    private static long trader(int i) { return 501L + i; }

    @Test
    void everyOrderEventFieldSurvivesGatewaySequencerJournalAndAgentAndAReplay() {
        List<byte[]> frames = frames();
        List<OrderEvent> expected = new ArrayList<>();
        FixParser parser = new FixParser();
        for (int i = 0; i < frames.size(); i++) {
            OrderEvent e = new OrderEvent();
            e.clearSessionFields();
            byte[] frame = frames.get(i);
            assertTrue(parser.parse(frame, 0, frame.length, e), "frame " + i + " parses");
            e.timestamp = FIRST_STAMP + i;
            e.participantId = participant(i);
            e.traderId = trader(i);
            expected.add(e);
        }

        List<OrderEvent> atEngine = Collections.synchronizedList(new ArrayList<>());
        CommandHandler tap = command -> atEngine.add(copy(command));
        AtomicLong clock = new AtomicLong(FIRST_STAMP);

        try (JournaledVenue venue = JournaledVenue.create(root, tap)) {
            OrderGateway gateway = venue.gateway(clock::getAndIncrement);
            venue.start();
            for (int i = 0; i < frames.size(); i++) gateway.onFrame(frames.get(i), participant(i), trader(i));

            awaitSize(atEngine, frames.size());
            for (int i = 0; i < frames.size(); i++) {
                assertSameFields(expected.get(i), atEngine.get(i), "at the engine, command " + i);
            }

            // Replay the recording: the journal holds exactly the same commands, seq from 1.
            Journal journal = venue.journal();
            RecordingDescriptor recording = journal.findRecording(Journal.INBOUND_STREAM_ID);
            OrderEventCodec codec = new OrderEventCodec();
            List<OrderEvent> replayed = new ArrayList<>();
            List<Long> seqs = new ArrayList<>();
            new JournalReader(journal.archive()).replayAll(recording.recordingId(), (buffer, offset, length, header) -> {
                OrderEvent e = new OrderEvent();
                seqs.add(codec.decode(buffer, offset, e));
                replayed.add(e);
            });
            assertEquals(frames.size(), replayed.size());
            for (int i = 0; i < frames.size(); i++) {
                assertEquals(i + 1, seqs.get(i), "seq of command " + i);
                assertSameFields(expected.get(i), replayed.get(i), "in the replay, command " + i);
            }
        }
    }

    @Test
    void everySessionFieldSurvivesGatewaySequencerJournalAndAgentAndAReplay() {
        // 1: distinctive values in every session field; the engine refuses them (tick, lot and scale
        //    are not the engine's), so a field lost at any copy point could not pass as its default.
        // 2: a valid open; 3: its close. Each stamped by the gateway's clock.
        byte[] oddSymbol = Sessions.symbol("BRK.B");
        List<OrderEvent> expected = List.of(
                Sessions.openCommand(20261231, oddSymbol, 7L, 3L, 99L, FIRST_STAMP),
                Sessions.openCommand(Sessions.BUSINESS_DATE, FIRST_STAMP + 1),
                Sessions.closeCommand(Sessions.BUSINESS_DATE, FIRST_STAMP + 2));

        List<OrderEvent> atEngine = Collections.synchronizedList(new ArrayList<>());
        CommandHandler tap = command -> atEngine.add(copy(command));
        AtomicLong clock = new AtomicLong(FIRST_STAMP);
        CapturingExecutionHandler executions = new CapturingExecutionHandler();

        try (JournaledVenue venue = JournaledVenue.create(root, tap)) {
            venue.outbound().handleEventsWith(executions);
            OrderGateway gateway = venue.gateway(clock::getAndIncrement);
            venue.start();
            gateway.publishSessionOpen(20261231, oddSymbol, 7L, 3L, 99L);
            gateway.publishSessionOpen(Sessions.BUSINESS_DATE, Sessions.symbol(), Prices.TICK, 1L, Prices.SCALE);
            gateway.publishSessionClose(Sessions.BUSINESS_DATE);

            awaitSize(atEngine, expected.size());
            for (int i = 0; i < expected.size(); i++) {
                assertSameFields(expected.get(i), atEngine.get(i), "at the engine, session command " + i);
            }
            List<CapturingExecutionHandler.Observed> events = executions.awaitAtLeast(2, 10_000);
            assertEquals(List.of(ExecutionEventType.SESSION_OPENED, ExecutionEventType.SESSION_CLOSED),
                    events.stream().map(CapturingExecutionHandler.Observed::eventType).toList(),
                    "the refused open published nothing; the valid open and its close did");
            assertEquals(Sessions.BUSINESS_DATE, events.get(0).businessDate());
            assertEquals(Sessions.BUSINESS_DATE, events.get(1).businessDate());
            assertEquals(VenueStatus.sessionWord(false, -1, Sessions.BUSINESS_DATE), venue.pipeline().session());

            Journal journal = venue.journal();
            RecordingDescriptor recording = journal.findRecording(Journal.INBOUND_STREAM_ID);
            OrderEventCodec codec = new OrderEventCodec();
            List<OrderEvent> replayed = new ArrayList<>();
            new JournalReader(journal.archive()).replayAll(recording.recordingId(), (buffer, offset, length, header) -> {
                OrderEvent e = new OrderEvent();
                codec.decode(buffer, offset, e);
                replayed.add(e);
            });
            assertEquals(expected.size(), replayed.size());
            for (int i = 0; i < expected.size(); i++) {
                assertSameFields(expected.get(i), replayed.get(i), "in the replay, session command " + i);
            }
        }

        // A restart with no snapshot recovers the session state by replaying those commands.
        integration.RecoveryScenario.deleteTree(JournaledVenue.config(root).snapshotDir());
        atEngine.clear();
        try (JournaledVenue again = JournaledVenue.create(root, tap)) {
            again.start();
            assertEquals(expected.size(), again.pipeline().replayedCommands());
            for (int i = 0; i < expected.size(); i++) {
                assertSameFields(expected.get(i), atEngine.get(i), "replayed at the engine, session command " + i);
            }
            assertEquals(VenueStatus.sessionWord(false, -1, Sessions.BUSINESS_DATE), again.pipeline().session());
        }
    }

    private static OrderEvent copy(OrderEvent src) {
        OrderEvent dst = new OrderEvent();
        try {
            for (Field f : FIELDS) {
                if (f.getType() == byte[].class) {
                    byte[] from = (byte[]) f.get(src);
                    System.arraycopy(from, 0, (byte[]) f.get(dst), 0, from.length);
                } else {
                    f.set(dst, f.get(src));
                }
            }
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
        return dst;
    }

    private static void assertSameFields(OrderEvent want, OrderEvent got, String context) {
        for (Field f : FIELDS) {
            Object a = EventFields.read(f, want);
            Object b = EventFields.read(f, got);
            assertTrue(EventFields.same(a, b), context + ": field " + f.getName()
                    + " expected " + EventFields.show(a) + " but was " + EventFields.show(b));
        }
    }

    private static void awaitSize(List<?> list, int n) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (list.size() < n) {
            if (System.currentTimeMillis() > deadline) fail("only " + list.size() + " of " + n + " commands reached the engine");
            LockSupport.parkNanos(1_000_000L);
        }
    }
}
