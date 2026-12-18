package journal;

import event.CapturingExecutionHandler;
import gateway.OrderGateway;
import integration.FixMessages;
import integration.JournaledVenue;
import integration.RecoveryScenario;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A hard kill in the middle of a journal write still recovers (P24-3, {@link TailRepair}).
 *
 * One child JVM runs the venue and is killed, so both recordings are left open. Each test then works on
 * a copy whose last record it cuts, as a kill between two pages of a write would (the kernel writes a
 * page at a time), or as a machine crash could inside a page. The copies leave out the dead run's driver
 * directory and Archive mark file, so no test waits out the 10 s heartbeat; {@code HardKillRecoveryTest}
 * covers that wait.
 */
class TornTailTest {

    private static final int ORDERS = 70;
    private static final int COMMANDS = ORDERS + (int) JournaledVenue.OPEN_SEQ;
    private static final int PAGE = 4096;

    @TempDir
    static Path shared;

    private static Path killed;

    @TempDir
    Path root;

    /** The venue to kill: every order rests, so inbound record k has exactly one outbound record, k. */
    public static final class Child {
        public static void main(String[] args) {
            JournaledVenue venue = JournaledVenue.create(Path.of(args[0]));
            OrderGateway gateway = venue.gateway(RecoveryScenario.countingClock(1_000L));
            venue.startAndOpen(gateway);
            for (int i = 0; i < ORDERS; i++) gateway.onFrame(FixMessages.limit(100 + i, '1', "100.00", 10));
            RecoveryScenario.await(() -> venue.pipeline().recordedSeq() == COMMANDS, "every event recorded");
            System.out.println("READY");
            System.out.flush();
            while (true) LockSupport.parkNanos(1_000_000_000L);
        }
    }

    @BeforeAll
    static void killAVenue() throws Exception {
        killed = shared.resolve("killed");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                Child.class.getName(), killed.toString()).redirectErrorStream(true).start();
        Thread watchdog = new Thread(() -> {
            try {
                if (!child.waitFor(60, TimeUnit.SECONDS)) child.destroyForcibly();
            } catch (InterruptedException ignored) {
                // the test is over
            }
        }, "torn-child-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        List<String> output = new ArrayList<>();
        boolean ready = false;
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!ready && (line = in.readLine()) != null) {
                output.add(line);
                ready = line.equals("READY");
            }
            // The recorder has offered every event; the Archive writes the last ones a moment later.
            if (ready) {
                RecoveryScenario.await(() -> frames(killed, Journal.OUTBOUND_STREAM_ID).size() == COMMANDS,
                        "the last event in the file");
            }
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "the child died");
        }
        assertTrue(ready, String.join("\n", output));
        assertEquals(COMMANDS, frames(killed, Journal.INBOUND_STREAM_ID).size());
    }

    @AfterAll
    static void forget() {
        killed = null;
    }

    @Test
    void anUndamagedTailIsLeftAlone() {
        copyKilled();
        assertEquals(List.of(), TailRepair.run(archive()));
        recoversWith(COMMANDS);
    }

    @Test
    void anInboundRecordCutAtAPageBoundaryIsRemovedAndTheRestRecovers() throws Exception {
        tornAndRecovered(Journal.INBOUND_STREAM_ID, true, f -> (f.offset() / PAGE + 1) * PAGE);
    }

    @Test
    void anOutboundRecordCutAtAPageBoundaryIsRemovedAndRegenerated() throws Exception {
        tornAndRecovered(Journal.OUTBOUND_STREAM_ID, true, f -> (f.offset() / PAGE + 1) * PAGE);
    }

    @Test
    void aRecordCutInsideAPageIsRemovedHoweverMuchOfItWasWritten() throws Exception {
        for (int stream : new int[] {Journal.INBOUND_STREAM_ID, Journal.OUTBOUND_STREAM_ID}) {
            for (int kept : new int[] {4, 32, 40, 56}) {   // the length alone, the header, the SBE header, half a body
                RecoveryScenario.deleteTree(root.resolve("venue"));
                tornAndRecovered(stream, false, f -> f.offset() + kept);
            }
        }
    }

    @Test
    void whateverLiesAfterTheCutRecordIsRemovedWithIt() throws Exception {
        copyKilled();
        List<Frame> in = frames(venue(), Journal.INBOUND_STREAM_ID);
        Frame torn = in.get(30);
        // A machine crash can lose one page and keep a later one: the record loses its body, later bytes stay.
        write(Journal.INBOUND_STREAM_ID, torn.offset() + 40, new byte[2 * PAGE]);
        cutFrom(Journal.OUTBOUND_STREAM_ID, frames(venue(), Journal.OUTBOUND_STREAM_ID).get(30).offset());
        assertEquals(1, TailRepair.run(archive()).size());
        assertEquals(30, frames(venue(), Journal.INBOUND_STREAM_ID).size());
        byte[] rest = bytes(venue(), Journal.INBOUND_STREAM_ID);
        for (int i = torn.offset(); i < rest.length; i++) assertEquals(0, rest[i], "byte " + i);
        recoversWith(30);
    }

    /** A whole record this build cannot read is evidence, never a torn tail: it stays and startup refuses. */
    @Test
    void aWholeRecordThatDoesNotDecodeStillRefusesStartupAndIsKept() throws Exception {
        for (int stream : new int[] {Journal.INBOUND_STREAM_ID, Journal.OUTBOUND_STREAM_ID}) {
            for (boolean newer : new boolean[] {true, false}) {
                RecoveryScenario.deleteTree(root.resolve("venue"));
                copyKilled();
                Frame last = frames(venue(), stream).get(COMMANDS - 1);
                byte[] body = new byte[last.length() - 32];
                System.arraycopy(bytes(venue(), stream), last.offset() + 32, body, 0, body.length);
                if (newer) body[6] = 3;   // the SBE header's version, one above this build's
                else new Random(24_3L).nextBytes(body);
                write(stream, last.offset() + 32, body);
                write(stream, last.offset() + 12, crc(body));
                byte[] before = bytes(venue(), stream);

                assertEquals(List.of(), TailRepair.run(archive()));
                RuntimeException refused = assertThrows(RuntimeException.class, () -> JournaledVenue.create(venue()));
                assertTrue(refused.getMessage().contains(newer ? "schema version 3" : "Foreign schema id"),
                        refused.getMessage());
                assertArrayEquals(before, bytes(venue(), stream), "nothing was removed");
            }
        }
    }

    /** Only a padding frame's header is written, so the Archive alone takes one that crosses a page for a tear. */
    @Test
    void aKillRightAfterPaddingRecovers() throws Exception {
        copyKilled();
        List<Frame> in = frames(venue(), Journal.INBOUND_STREAM_ID);
        int end = in.get(COMMANDS - 1).offset() + in.get(COMMANDS - 1).length();
        int fileLength = bytes(venue(), Journal.INBOUND_STREAM_ID).length;
        byte[] header = new byte[32];
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(0, fileLength - end).putShort(6, (short) 0)
                .putInt(12, 77);
        write(Journal.INBOUND_STREAM_ID, end, header);
        List<TailRepair.Cut> cuts = TailRepair.run(archive());
        assertEquals(1, cuts.size());
        assertTrue(cuts.get(0).padding());
        recoversWith(COMMANDS);
    }

    @Test
    void aClosedRecordingIsNeverTouched() throws Exception {
        copyKilled();
        recoversWith(COMMANDS);   // closes cleanly
        Frame last = frames(venue(), Journal.INBOUND_STREAM_ID).get(COMMANDS);
        write(Journal.INBOUND_STREAM_ID, last.offset() + 40, new byte[16]);
        byte[] before = bytes(venue(), Journal.INBOUND_STREAM_ID);
        assertEquals(List.of(), TailRepair.run(archive()));
        assertArrayEquals(before, bytes(venue(), Journal.INBOUND_STREAM_ID));
    }

    @Test
    void aLiveJournalIsRefusedAsAnyLiveInstanceAndAnEmptyFolderIsNothingToDo() {
        assertEquals(List.of(), TailRepair.run(root.resolve("nothing")));
        try (Journal live = Journal.launch(JournaledVenue.config(venue()))) {
            live.openRecordedPublication(Journal.INBOUND_STREAM_ID);
            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> TailRepair.run(archive()));
            assertTrue(Journal.isLiveHeartbeat(refused), refused.getMessage());
        }
    }

    // --- helpers -------------------------------------------------------------------------------------

    private record Frame(int offset, int length) { }

    private interface KeptTo {
        int offset(Frame torn);
    }

    /** Tears one record, the last of its recording, and shows the venue recovers everything before it. */
    private void tornAndRecovered(int stream, boolean crossesPage, KeptTo kept) throws Exception {
        copyKilled();
        List<Frame> frames = frames(venue(), stream);
        int k = -1;
        for (int i = 20; i < frames.size() && k < 0; i++) {
            Frame f = frames.get(i);
            if ((f.offset() / PAGE != (f.offset() + f.length() - 1) / PAGE) == crossesPage) k = i;
        }
        assertTrue(k > 0, "a record to tear");
        Frame torn = frames.get(k);
        cutFrom(stream, kept.offset(torn));
        boolean inbound = stream == Journal.INBOUND_STREAM_ID;
        // The engine applies only what the Archive has written, so an event never outlives its command.
        int other = inbound ? Journal.OUTBOUND_STREAM_ID : Journal.INBOUND_STREAM_ID;
        cutFrom(other, frames(venue(), other).get(inbound ? k : k + 1).offset());

        Path archive = archive();
        Path checked = root.resolve("checked");
        RecoveryScenario.deleteTree(checked);
        RecoveryScenario.copyTree(archive, checked);
        assertEquals(List.of(new TailRepair.Cut(recordingId(stream), stream, torn.offset(), torn.length(), false)),
                TailRepair.run(checked));
        assertEquals(List.of(), TailRepair.run(checked), "a second pass finds nothing");

        recoversWith(inbound ? k : k + 1);   // the venue itself repairs the original
    }

    /** Starts the venue on the copy, checks its history, trades once, stops it and starts it again. */
    private void recoversWith(int commands) {
        JournaledVenue venue = JournaledVenue.create(venue());
        OrderGateway gateway = venue.gateway(RecoveryScenario.countingClock(4_000_000_000_000_000_000L));
        venue.start();
        assertEquals(commands, venue.pipeline().replayedCommands());
        gateway.onFrame(FixMessages.limit(9_000, '1', "99.00", 1));
        RecoveryScenario.await(() -> venue.pipeline().appliedSeq() == commands + 1, "a command after recovery");
        venue.close();

        try (Journal journal = Journal.launch(JournaledVenue.config(venue()))) {
            List<CapturingExecutionHandler.Observed> events = OutboundRecordings.readAll(journal);
            OutboundRecordings.assertGapFreeFromOne(events);
            assertEquals(commands + 1, events.size(), "every command has its one event, once");
        }
        JournaledVenue again = JournaledVenue.create(venue());
        again.gateway(RecoveryScenario.countingClock(4_100_000_000_000_000_000L));
        again.start();
        assertEquals(commands + 1, again.pipeline().appliedSeq());
        again.close();
    }

    private Path venue() {
        return root.resolve("venue");
    }

    private Path archive() {
        return JournaledVenue.config(venue()).archiveDir();
    }

    private void copyKilled() {
        RecoveryScenario.copyTree(JournaledVenue.config(killed).archiveDir(), mkdirs(archive()));
        try {
            Files.deleteIfExists(archive().resolve("archive-mark.dat"));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static Path mkdirs(Path dir) {
        try {
            return Files.createDirectories(dir);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** The outbound recording is opened first, so it is recording 0. */
    private static long recordingId(int stream) {
        return stream == Journal.OUTBOUND_STREAM_ID ? 0 : 1;
    }

    private static Path segment(Path venue, int stream) {
        return JournaledVenue.config(venue).archiveDir().resolve(recordingId(stream) + "-0.rec");
    }

    private static byte[] bytes(Path venue, int stream) {
        try {
            return Files.readAllBytes(segment(venue, stream));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static List<Frame> frames(Path venue, int stream) {
        ByteBuffer b = ByteBuffer.wrap(bytes(venue, stream)).order(ByteOrder.LITTLE_ENDIAN);
        List<Frame> frames = new ArrayList<>();
        int at = 0;
        while (at + 32 <= b.capacity() && b.getInt(at) > 0) {
            int aligned = (b.getInt(at) + 31) & ~31;
            frames.add(new Frame(at, aligned));
            at += aligned;
        }
        return frames;
    }

    private void write(int stream, int offset, byte[] bytes) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(segment(venue(), stream).toFile(), "rw")) {
            file.seek(offset);
            file.write(bytes);
        }
    }

    /** Zeros from {@code offset} on: what was never written. */
    private void cutFrom(int stream, int offset) throws IOException {
        write(stream, offset, new byte[bytes(venue(), stream).length - offset]);
    }

    private static byte[] crc(byte[] body) {
        CRC32C crc = new CRC32C();
        crc.update(body);
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((int) crc.getValue()).array();
    }
}
