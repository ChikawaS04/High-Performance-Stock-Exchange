package integration;

import codec.ExecutionEventCodec;
import codec.LegacyMessages;
import codec.MessageHeaderDecoder;
import codec.MessageHeaderEncoder;
import codec.OrderEventCodec;
import config.ExchangeConfig;
import engine.MatchingEngine;
import engine.MatchingEngineHandler;
import event.ExecutionEvent;
import event.ExecutionEventType;
import event.OrderEvent;
import event.OutboundPipeline;
import event.RejectReason;
import gateway.OrderGateway;
import journal.Journal;
import journal.JournalReader;
import journal.RecordedPublication;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import static integration.RecoveryScenario.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Who owns an order, from raw FIX bytes to the engine, on the recorded outbound stream, through a replay, a
 * snapshot and a restart (P24-3, D8), over journals of schema version 1, version 2 and both.
 */
class OwnerJournalTest {

    private static final long FIRM_A = 1_001L;
    private static final long FIRM_B = 1_002L;
    private static final long HOUSE = 1L;
    private static final long NONE = -1L;

    @TempDir
    Path root;

    /** One event's owner fields, with what they are about. */
    private record Owned(long seq, ExecutionEventType type, long orderId, long owner, RejectReason reason,
                         long aggressor, long passive) {
        static Owned of(ExecutionEvent e) {
            return new Owned(e.seq, e.eventType, e.orderId, e.ownerParticipantId, e.rejectReason,
                    e.aggressorParticipantId, e.passiveParticipantId);
        }

        @Override
        public String toString() {
            return type + " " + orderId + " owner=" + owner + (reason == null ? "" : " " + reason)
                    + (aggressor == NONE ? "" : " " + aggressor + "/" + passive);
        }
    }

    /** Every outbound event type, two firms and the house, and commands that name nobody. Commands 2 to 18. */
    private static void script(OrderGateway g) {
        g.onFrame(FixMessages.limit(10, '2', "150.00", 10), FIRM_A, 7);          // rests
        g.onFrame(FixMessages.limit(11, '1', "150.00", 4), FIRM_B, 8);           // fills 4 of 10
        g.onFrame(FixMessages.limit(12, '1', "150.00", 9, '3'), FIRM_B, 9);      // IOC: fills 6, 3 expire
        g.onFrame(FixMessages.limit(13, '1', "149.00", 5), FIRM_A, 7);           // rests
        g.onFrame(FixMessages.cancel(14, 13), FIRM_A, 7);                        // its own
        g.onFrame(FixMessages.cancel(15, 999), FIRM_B, 8);                       // unknown: the canceller's reject
        g.onFrame(FixMessages.limit(16, '1', "149.00", 5), FIRM_A, 7);           // rests
        g.onFrame(FixMessages.limit(16, '1', "149.00", 5), FIRM_B, 8);           // the same id, its own order
        g.onFrame(FixMessages.cancel(17, 16), FIRM_B, 8);                        // its own 16: firm A's stays
        g.onFrame(FixMessages.cancel(22, 13), FIRM_B, 8);                        // firm A's id, gone either way
        g.onFrame(FixMessages.limit(23, '1', "149.00", 5), FIRM_A, 7);           // rests
        g.onFrame(FixMessages.cancel(24, 23), FIRM_B, 8);                        // firm A's, resting: refused
        g.onFrame(FixMessages.limit(18, '1', "148.00", 5), NONE, NONE);          // names nobody
        g.onFrame(FixMessages.cancel(19, 18), NONE, NONE);                       // names nobody
        g.onFrame(FixMessages.limit(20, '1', "148.00", 5), HOUSE, NONE);         // the house has no trader
        g.onFrame(FixMessages.limit(21, '1', "147.00", 5));                      // the house overload
        g.publishSessionClose(JournaledVenue.BUSINESS_DATE);
    }

    private static final int COMMANDS = 18;
    private static final List<String> EXPECTED = List.of(
            "SESSION_OPENED -1 owner=-1",
            "ORDER_ACCEPTED 10 owner=1001",
            "ORDER_FILLED 11 owner=1002 1002/1001",
            "ORDER_PARTIALLY_FILLED 12 owner=1002 1002/1001",
            "ORDER_EXPIRED 12 owner=1002",
            "ORDER_ACCEPTED 13 owner=1001",
            "ORDER_CANCELLED 13 owner=1001",
            "ORDER_REJECTED 999 owner=1002",
            "ORDER_ACCEPTED 16 owner=1001",
            "ORDER_ACCEPTED 16 owner=1002",
            "ORDER_CANCELLED 16 owner=1002",
            "ORDER_REJECTED 13 owner=1002",
            "ORDER_ACCEPTED 23 owner=1001",
            "ORDER_REJECTED 23 owner=1002",
            "ORDER_REJECTED 18 owner=-1 NO_PARTICIPANT",
            "ORDER_REJECTED 18 owner=-1 NO_PARTICIPANT",
            "ORDER_ACCEPTED 20 owner=1",
            "ORDER_ACCEPTED 21 owner=1",
            "SESSION_CLOSED -1 owner=-1");

    private static List<String> text(List<Owned> events) {
        return events.stream().map(Owned::toString).toList();
    }

    private static List<Owned> owned(List<ExecutionEvent> events) {
        return events.stream().map(Owned::of).toList();
    }

    /** The whole inbound recording applied to a fresh engine. */
    private static List<Owned> regenerate(Journal journal) {
        List<Owned> out = Collections.synchronizedList(new ArrayList<>());
        OutboundPipeline outbound = new OutboundPipeline();
        outbound.handleEventsWith((e, s, end) -> out.add(Owned.of(e)));
        MatchingEngine engine = new MatchingEngine();
        MatchingEngineHandler handler = new MatchingEngineHandler(engine, outbound.getRingBuffer());
        engine.setExecutionListener(handler);
        outbound.start();
        try {
            OrderEventCodec codec = new OrderEventCodec();
            OrderEvent command = new OrderEvent();
            new JournalReader(journal.archive()).replayAll(journal.findRecording(Journal.INBOUND_STREAM_ID).recordingId(),
                    (buffer, offset, length, header) -> handler.onCommand(command, codec.decode(buffer, offset, command)));
            await(outbound::isDrained, "the replay drained");
        } finally {
            outbound.halt();
        }
        return out;
    }

    @Test
    void theOwnerIsRightOnEveryEventLiveRecordedAndReplayed() {
        List<Owned> live = Collections.synchronizedList(new ArrayList<>());
        try (JournaledVenue venue = JournaledVenue.create(root)) {
            venue.outbound().handleEventsWith((e, s, end) -> live.add(Owned.of(e)));
            OrderGateway gateway = venue.gateway();
            venue.startAndOpen(gateway);
            script(gateway);
            await(() -> venue.pipeline().appliedSeq() == COMMANDS && live.size() == EXPECTED.size(),
                    "every command applied: the engine is still running after the commands that name nobody");
            assertEquals(EXPECTED, text(live));
            assertEquals(live, owned(ReporterHarness.recordedEvents(venue.journal(), EXPECTED.size())));
            assertEquals(live, regenerate(venue.journal()));
            assertTrue(venue.fatals().isEmpty());
        }
        Set<ExecutionEventType> seen = EnumSet.noneOf(ExecutionEventType.class);
        live.forEach(o -> seen.add(o.type()));
        assertEquals(EnumSet.allOf(ExecutionEventType.class), seen, "the script produces every event type");
        // Every command type was journaled, so a restart replays each, the ones that name nobody included.
        RecoveryScenario.deleteTree(JournaledVenue.config(root).snapshotDir());
        try (JournaledVenue again = JournaledVenue.create(root)) {
            again.start();
            assertEquals(COMMANDS, again.pipeline().replayedCommands());
            assertFalse(again.engine().hasOpenOrder(18));
            assertTrue(again.engine().hasOpenOrder(FIRM_A, 16));
            assertFalse(again.engine().hasOpenOrder(FIRM_B, 16));
            assertTrue(again.engine().hasOpenOrder(FIRM_A, 23));
            assertTrue(again.engine().hasOpenOrder(20));
        }
    }

    /** The snapshot (still schema version 3) carries the participant, so a resting order keeps its owner. */
    @Test
    void aRestingOrderKeepsItsOwnerThroughASnapshot() {
        try (JournaledVenue venue = JournaledVenue.create(root)) {
            OrderGateway gateway = venue.gateway();
            venue.startAndOpen(gateway);
            gateway.onFrame(FixMessages.limit(10, '2', "150.00", 10), FIRM_A, 7);
            gateway.onFrame(FixMessages.limit(11, '2', "151.00", 10), FIRM_A, 7);
            await(() -> venue.pipeline().appliedSeq() == 3, "applied");
        }
        try (JournaledVenue again = JournaledVenue.create(root)) {
            OrderGateway gateway = again.gateway();
            again.startAndOpen(gateway);
            assertEquals(0, again.pipeline().replayedCommands(), "recovered from the shutdown snapshot alone");
            gateway.onFrame(FixMessages.limit(12, '1', "150.00", 10), FIRM_B, 8);
            gateway.onFrame(FixMessages.cancel(13, 11), FIRM_A, 7);
            assertEquals(List.of("SESSION_OPENED -1 owner=-1", "ORDER_ACCEPTED 10 owner=1001",
                            "ORDER_ACCEPTED 11 owner=1001", "ORDER_FILLED 12 owner=1002 1002/1001",
                            "ORDER_CANCELLED 11 owner=1001"),
                    text(owned(ReporterHarness.recordedEvents(again.journal(), 5))));
        }
    }

    /** One id resting in two firms and the house at once comes back from a snapshot as three orders (P24-4, D9). */
    @Test
    void oneClOrdIdRestingInThreeParticipantsSurvivesASnapshot() {
        try (JournaledVenue venue = JournaledVenue.create(root)) {
            OrderGateway gateway = venue.gateway();
            venue.startAndOpen(gateway);
            gateway.onFrame(FixMessages.limit(10, '2', "150.00", 10), FIRM_A, 7);
            gateway.onFrame(FixMessages.limit(10, '2', "151.00", 11), FIRM_B, 8);
            gateway.onFrame(FixMessages.limit(10, '2', "152.00", 12));
            await(() -> venue.pipeline().appliedSeq() == 4, "applied");
        }
        try (JournaledVenue again = JournaledVenue.create(root)) {
            OrderGateway gateway = again.gateway();
            again.startAndOpen(gateway);
            assertEquals(0, again.pipeline().replayedCommands(), "recovered from the shutdown snapshot alone");
            gateway.onFrame(FixMessages.cancel(11, 10), FIRM_B, 8);
            gateway.onFrame(FixMessages.cancel(12, 10), FIRM_B, 8);      // its own is gone; the others are not its to see
            await(() -> again.pipeline().appliedSeq() == 6, "applied");
            assertEquals(List.of("ORDER_CANCELLED 10 owner=1002", "ORDER_REJECTED 10 owner=1002"),
                    text(owned(ReporterHarness.recordedEvents(again.journal(), 6))).subList(4, 6));
            assertTrue(again.engine().hasOpenOrder(FIRM_A, 10));
            assertFalse(again.engine().hasOpenOrder(FIRM_B, 10));
            assertTrue(again.engine().hasOpenOrder(HOUSE, 10));
        }
    }

    // --- journals written by older and newer builds ---

    /** Rewrites a message already encoded at 0; returns its length. */
    private interface Rewrite {
        int apply(UnsafeBuffer buffer, int length);
    }

    private static final Rewrite V1 = (b, length) -> LegacyMessages.toVersion1(b, 0, length);
    private static final Rewrite V3 = (b, length) -> {
        new MessageHeaderEncoder().wrap(b, 0).version(3);
        return length;
    };

    private static void offer(RecordedPublication recorded, UnsafeBuffer buffer, int length) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (recorded.publication().offer(buffer, 0, length) < 0) {
            if (System.currentTimeMillis() > deadline) fail("offer refused");
            LockSupport.parkNanos(10_000L);
        }
    }

    /** Copies {@code from}'s two recordings into a new venue directory, each message through {@code rewrite}. */
    private static void rewriteJournal(Path from, Path to, Rewrite inbound, Rewrite outbound) {
        List<byte[]> commands = messages(from, Journal.INBOUND_STREAM_ID);
        List<byte[]> events = messages(from, Journal.OUTBOUND_STREAM_ID);
        try (Journal journal = Journal.launch(JournaledVenue.config(to))) {
            write(journal.openRecordedPublication(Journal.INBOUND_STREAM_ID), commands, inbound);
            write(journal.openRecordedPublication(Journal.OUTBOUND_STREAM_ID), events, outbound);
        }
    }

    private static void write(RecordedPublication recorded, List<byte[]> messages, Rewrite rewrite) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[512]);
        for (byte[] m : messages) {
            buffer.putBytes(0, m);
            offer(recorded, buffer, rewrite.apply(buffer, m.length));
        }
    }

    private static List<byte[]> messages(Path dir, int stream) {
        List<byte[]> out = new ArrayList<>();
        try (Journal journal = Journal.launch(JournaledVenue.config(dir))) {
            new JournalReader(journal.archive()).replayAll(journal.findRecording(stream).recordingId(),
                    (buffer, offset, length, header) -> {
                        byte[] m = new byte[length];
                        buffer.getBytes(offset, m);
                        out.add(m);
                    });
        }
        return out;
    }

    private static List<Integer> versions(Journal journal, int stream) {
        List<Integer> out = new ArrayList<>();
        MessageHeaderDecoder header = new MessageHeaderDecoder();
        new JournalReader(journal.archive()).replayAll(journal.findRecording(stream).recordingId(),
                (buffer, offset, length, h) -> out.add(header.wrap(buffer, offset).version()));
        return out;
    }

    /** What the venue before P24-3 could have written: a resting sell, a partial fill, a resting buy. */
    private Path version1Journal() {
        Path written = root.resolve("written");
        try (JournaledVenue venue = JournaledVenue.create(written)) {
            OrderGateway gateway = venue.gateway();
            venue.startAndOpen(gateway);
            gateway.onFrame(FixMessages.limit(10, '2', "150.00", 10));
            gateway.onFrame(FixMessages.limit(11, '1', "150.00", 4));
            gateway.onFrame(FixMessages.limit(12, '1', "149.00", 5));
            await(() -> venue.pipeline().appliedSeq() == 4, "applied");
        }
        Path legacy = root.resolve("legacy");
        rewriteJournal(written, legacy, V1, V1);
        return legacy;
    }

    @Test
    void aVersion1JournalReplaysAsParticipant1AndAMixedOneWithTheRightOwners() {
        Path legacy = version1Journal();
        List<String> before = List.of("SESSION_OPENED -1 owner=-1", "ORDER_ACCEPTED 10 owner=1",
                "ORDER_FILLED 11 owner=1 1/1", "ORDER_ACCEPTED 12 owner=1");
        try (JournaledVenue venue = JournaledVenue.create(legacy)) {
            OrderGateway gateway = venue.gateway();
            venue.startAndOpen(gateway);
            assertEquals(4, venue.pipeline().replayedCommands(), "no snapshot: the whole version 1 journal replays");
            assertEquals(before, text(owned(ReporterHarness.recordedEvents(venue.journal(), 4))));
            gateway.onFrame(FixMessages.limit(13, '1', "150.00", 6), FIRM_A, 7);     // fills the rest of 10
            gateway.onFrame(FixMessages.limit(14, '2', "149.00", 8), FIRM_B, 8);     // fills 12, 3 rest
            await(() -> venue.pipeline().appliedSeq() == 6, "applied");
            await(() -> ReporterHarness.recordedEvents(venue.journal()).size() == 7, "recorded");
            assertEquals(List.of(1, 1, 1, 1, 2, 2), versions(venue.journal(), Journal.INBOUND_STREAM_ID));
            assertEquals(List.of(1, 1, 1, 1, 2, 2, 2), versions(venue.journal(), Journal.OUTBOUND_STREAM_ID));
        }
        RecoveryScenario.deleteTree(JournaledVenue.config(legacy).snapshotDir());   // recover by replay alone
        try (JournaledVenue again = JournaledVenue.create(legacy)) {
            again.startAndOpen(again.gateway());
            assertEquals(6, again.pipeline().replayedCommands());
            List<String> all = new ArrayList<>(before);
            all.addAll(List.of("ORDER_FILLED 13 owner=1001 1001/1", "ORDER_PARTIALLY_FILLED 14 owner=1002 1002/1",
                    "ORDER_ACCEPTED 14 owner=1002"));
            assertEquals(all, text(owned(ReporterHarness.recordedEvents(again.journal(), 7))));
            assertEquals(all, text(regenerate(again.journal())));
        }
    }

    /** A crash can leave the outbound recording behind: the version 1 tail is regenerated and recorded again. */
    @Test
    void aVersion1JournalWithNoOutboundRecordingIsRebuilt() {
        Path written = root.resolve("w");
        Path legacy = root.resolve("l");
        try (JournaledVenue venue = JournaledVenue.create(written)) {
            OrderGateway gateway = venue.gateway();
            venue.startAndOpen(gateway);
            gateway.onFrame(FixMessages.limit(10, '2', "150.00", 10));
            await(() -> venue.pipeline().appliedSeq() == 2, "applied");
        }
        List<byte[]> commands = messages(written, Journal.INBOUND_STREAM_ID);
        try (Journal journal = Journal.launch(JournaledVenue.config(legacy))) {
            write(journal.openRecordedPublication(Journal.INBOUND_STREAM_ID), commands, V1);
        }
        try (JournaledVenue again = JournaledVenue.create(legacy)) {
            again.startAndOpen(again.gateway());
            assertEquals(List.of("SESSION_OPENED -1 owner=-1", "ORDER_ACCEPTED 10 owner=1"),
                    text(owned(ReporterHarness.recordedEvents(again.journal(), 2))));
        }
    }

    @Test
    void aJournalFromANewerBuildRefusesStartup() {
        Path written = root.resolve("w");
        try (JournaledVenue venue = JournaledVenue.create(written)) {
            OrderGateway gateway = venue.gateway();
            venue.startAndOpen(gateway);
            gateway.onFrame(FixMessages.limit(10, '2', "150.00", 10), FIRM_A, 7);
            await(() -> venue.pipeline().appliedSeq() == 2, "applied");
        }
        Rewrite same = (b, length) -> length;
        Path inbound = root.resolve("in");
        Path outbound = root.resolve("out");
        rewriteJournal(written, inbound, V3, same);
        rewriteJournal(written, outbound, same, V3);
        for (Path dir : List.of(inbound, outbound)) {
            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> JournaledVenue.create(dir));
            assertTrue(refused.getMessage().contains("schema version 3, newer than this build's 2"), refused.getMessage());
        }
    }

    // --- sizes on disk, measured from the recording (amendment c) ---

    @Test
    void theRecordedFrameSizesAtVersion1AndVersion2() {
        Path v2 = root.resolve("v2");
        Path v1 = root.resolve("v1");
        try (JournaledVenue venue = JournaledVenue.create(v2)) {
            OrderGateway gateway = venue.gateway();
            venue.startAndOpen(gateway);
            script(gateway);
            await(() -> venue.pipeline().appliedSeq() == COMMANDS, "applied");
        }
        rewriteJournal(v2, v1, V1, V1);

        Map<String, Long> at1 = frameSizes(v1);
        Map<String, Long> at2 = frameSizes(v2);
        Map<String, Long> expected1 = new java.util.TreeMap<>();
        Map<String, Long> expected2 = new java.util.TreeMap<>();
        for (String command : List.of("NEW_ORDER", "CANCEL_ORDER", "SESSION_OPEN", "SESSION_CLOSE")) {
            expected1.put(command, command.equals("SESSION_CLOSE") ? 64L : 96L);
            expected2.put(command, command.equals("NEW_ORDER") ? 128L : command.equals("SESSION_CLOSE") ? 64L : 96L);
        }
        for (ExecutionEventType type : ExecutionEventType.values()) {
            expected1.put(type.name(), 160L);
            expected2.put(type.name(), 160L);
        }
        System.out.println("OwnerJournalTest: recorded bytes per message, v1 " + at1 + ", v2 " + at2);
        assertEquals(expected1, at1);
        assertEquals(expected2, at2);
    }

    /** Bytes each message type takes in its recording: the frame, its header and its padding. */
    private static Map<String, Long> frameSizes(Path dir) {
        Map<String, Long> sizes = new LinkedHashMap<>();
        ExchangeConfig config = JournaledVenue.config(dir);
        try (Journal journal = Journal.launch(config)) {
            OrderEventCodec commands = new OrderEventCodec();
            OrderEvent command = new OrderEvent();
            ExecutionEventCodec events = new ExecutionEventCodec();
            ExecutionEvent event = new ExecutionEvent();
            for (int stream : List.of(Journal.INBOUND_STREAM_ID, Journal.OUTBOUND_STREAM_ID)) {
                long[] last = {journal.findRecording(stream).startPosition()};
                new JournalReader(journal.archive()).replayAll(journal.findRecording(stream).recordingId(),
                        (buffer, offset, length, header) -> {
                            long bytes = header.position() - last[0];
                            last[0] = header.position();
                            String name;
                            if (stream == Journal.INBOUND_STREAM_ID) {
                                commands.decode(buffer, offset, command);
                                name = command.eventType.name();
                            } else {
                                events.decode(buffer, offset, event);
                                name = event.eventType.name();
                            }
                            Long before = sizes.putIfAbsent(name, bytes);
                            assertTrue(before == null || before == bytes, name + " took " + before + " and " + bytes);
                        });
            }
        }
        return new java.util.TreeMap<>(sizes);
    }
}
