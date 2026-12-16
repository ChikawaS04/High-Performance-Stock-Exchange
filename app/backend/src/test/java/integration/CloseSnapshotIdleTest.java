package integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.ExchangeConfig;
import engine.AppliedListener;
import gateway.OrderGateway;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import journal.JournaledPipeline;
import journal.RetentionTiming;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import publisher.L3Publisher;
import recovery.EngineStates;
import recovery.RestoredSnapshot;
import recovery.SnapshotSink;
import recovery.SnapshotStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static integration.RecoveryScenario.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * P24-pre: a snapshot the writer was too busy to take at the session close is taken on the engine
 * agent's next idle cycle, with no command after the close. Before P24-pre it waited for the next
 * command, so in a quiet venue the closed date had no close snapshot.
 *
 * The writer is held busy by a {@link SnapshotSink} that blocks the first periodic snapshot (seq 4,
 * SNAPSHOT_INTERVAL 4) until the test releases it. The SESSION_CLOSE (seq 5) is applied while it is
 * held, so its snapshot is deferred. Idle cycles are counted by wrapping the applier's listener
 * ({@link JournaledPipeline.Seams#appliedTap()}), never by sleeping.
 */
class CloseSnapshotIdleTest {

    private static final int DAY = 20261102;
    private static final long CLOSE_SEQ = 5;
    private static final long LAST_SEQ = 10;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path root;

    /** Counts the agent's idle cycles and applied commands; delegates both to the scheduler. */
    private static final class Counting implements AppliedListener {
        final AppliedListener delegate;
        final AtomicLong applied = new AtomicLong();
        final AtomicLong idle = new AtomicLong();
        /** The applied count when the first idle cycle ran, or -1 before it. */
        final AtomicLong appliedAtFirstIdle = new AtomicLong(-1);

        Counting(AppliedListener delegate) {
            this.delegate = delegate;
        }

        @Override
        public void onApplied(long seq, long position) {
            applied.incrementAndGet();
            delegate.onApplied(seq, position);
        }

        @Override
        public void onIdle(long seq, long position) {
            appliedAtFirstIdle.compareAndSet(-1, applied.get());
            idle.incrementAndGet();
            delegate.onIdle(seq, position);
        }

        /** Waits for {@code n} more idle cycles: the engine thread has passed its idle path that often. */
        void awaitIdleCycles(long n) {
            long target = idle.get() + n;
            await(() -> idle.get() >= target, n + " idle cycles");
        }
    }

    /** Holds the first snapshot it is given until released, then writes every snapshot to the directory. */
    private static final class HeldSink implements SnapshotSink {
        final SnapshotStore store;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();

        HeldSink(Path dir) {
            this.store = new SnapshotStore(dir);
        }

        @Override
        public void write(org.agrona.DirectBuffer body, int length, long seq) throws IOException {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                try {
                    if (!release.await(30, TimeUnit.SECONDS)) throw new IOException("never released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            store.write(body, length, seq);
        }
    }

    private ExchangeConfig config() {
        return JournaledVenue.config(root, 4);
    }

    private Path snapshotDir() {
        return config().snapshotDir();
    }

    private Set<String> snapshotFiles() throws IOException {
        try (Stream<Path> files = Files.list(snapshotDir())) {
            return files.map(p -> p.getFileName().toString()).collect(TreeSet::new, Set::add, Set::addAll);
        }
    }

    private static Set<String> names(long... seqs) {
        Set<String> names = new TreeSet<>();
        for (long seq : seqs) names.add(SnapshotStore.fileName(seq));
        return names;
    }

    private RestoredSnapshot closeSnapshot() {
        return JournalRetentionTest.closeSnapshot(new SnapshotStore(snapshotDir()), DAY);
    }

    /**
     * Opens DAY (seq 1), rests three bids (seqs 2 to 4; the periodic snapshot of 4 is held), closes DAY
     * (seq 5) while it is held, proves the idle path leaves the deferred close alone while the writer is
     * busy, then releases the writer and sends nothing more.
     */
    private void closeWhileTheWriterIsBusy(JournaledVenue venue, OrderGateway gateway, HeldSink sink,
                                           Counting counting) throws Exception {
        venue.sessionController(gateway).open(DAY);
        gateway.onFrame(FixMessages.limit(1, '1', "99.00", 10));
        gateway.onFrame(FixMessages.limit(2, '1', "98.00", 20));
        gateway.onFrame(FixMessages.limit(3, '1', "97.00", 30));
        assertTrue(sink.entered.await(20, TimeUnit.SECONDS), "the periodic snapshot of seq 4 is held");
        venue.sessionController(gateway).close(DAY);
        await(() -> venue.pipeline().appliedSeq() == CLOSE_SEQ, "the close applied");

        counting.awaitIdleCycles(200);
        assertNull(closeSnapshot(), "no close snapshot while the writer is busy");
        assertEquals(1, sink.calls.get(), "the busy writer was handed nothing more");

        sink.release.countDown();   // the writer goes idle; no command follows
    }

    @Test
    void aCloseDeferredByABusyWriterLandsWithNoCommandAfterTheClose() throws Exception {
        HeldSink sink = new HeldSink(snapshotDir());
        Counting[] tap = new Counting[1];
        JournaledVenue venue = JournaledVenue.create(config(), new JournaledPipeline.Seams(null, sink, null,
                RetentionTiming.ON_REQUEST, scheduler -> tap[0] = new Counting(scheduler)));
        OrderGateway gateway = venue.gateway(RecoveryScenario.countingClock(1_000L));
        venue.start();
        try {
            closeWhileTheWriterIsBusy(venue, gateway, sink, tap[0]);

            await(() -> closeSnapshot() != null, "the close snapshot, with no command after the close");
            RestoredSnapshot close = closeSnapshot();
            assertEquals(CLOSE_SEQ, close.inboundSeq(), "cut at the SESSION_CLOSE's own seq");
            assertEquals(DAY, close.closeDate());
            assertFalse(close.sessionOpen());
            assertEquals(DAY, close.lastClosedBusinessDate());
            assertEquals(CLOSE_SEQ, venue.pipeline().appliedSeq(), "nothing was applied after the close");

            await(() -> venue.pipeline().snapshotWriter().isIdle(), "the writer idle");
            tap[0].awaitIdleCycles(200);
            assertEquals(2, sink.calls.get(), "the periodic snapshot and the close snapshot, nothing more");
            assertEquals(2L, venue.pipeline().snapshotWriter().writtenCount());
            assertEquals(names(4, CLOSE_SEQ), snapshotFiles(), "no duplicate or extra snapshot");
        } finally {
            venue.close();
        }
        assertEquals(names(4, CLOSE_SEQ), snapshotFiles(), "the shutdown snapshot of seq 5 already exists");
    }

    @Test
    void aCloseCutOnIdleBeforeTheNextOpenRestoresAndReplaysTheOpenToTheSameState() throws Exception {
        HeldSink sink = new HeldSink(snapshotDir());
        Counting[] tap = new Counting[1];
        JournaledVenue venue = JournaledVenue.create(config(), new JournaledPipeline.Seams(null, sink, null,
                RetentionTiming.ON_REQUEST, scheduler -> tap[0] = new Counting(scheduler)));
        OrderGateway gateway = venue.gateway(RecoveryScenario.countingClock(1_000L));
        venue.start();
        List<String> engineState;
        long session;
        long publishedSeq;
        JsonNode liveL3;
        try {
            closeWhileTheWriterIsBusy(venue, gateway, sink, tap[0]);
            await(() -> closeSnapshot() != null, "the close snapshot on idle");
            assertEquals(CLOSE_SEQ, closeSnapshot().inboundSeq(), "cut between SESSION_CLOSE and SESSION_OPEN");

            // The next day: SESSION_OPEN (6), a cross (7, 8: a trade), and two resting orders (9, 10).
            venue.sessionController(gateway).open(DAY + 1);
            gateway.onFrame(FixMessages.limit(4, '2', "101.00", 40));
            gateway.onFrame(FixMessages.limit(5, '1', "101.00", 15));
            gateway.onFrame(FixMessages.limit(6, '2', "102.00", 25));
            gateway.onFrame(FixMessages.limit(7, '1', "99.00", 5));
            await(() -> venue.pipeline().appliedSeq() == LAST_SEQ, "the next day's commands applied");
            await(() -> venue.pipeline().publishedSeq() == venue.pipeline().recordedSeq()
                    && venue.pipeline().recordedSeq() > 0, "the EXEC stream recorded");

            engineState = EngineStates.describe(venue.engine());
            session = venue.pipeline().session();
            publishedSeq = venue.pipeline().publishedSeq();
            liveL3 = l3Snapshot(venue.pipeline().l3Publisher());
        } finally {
            venue.close();
        }

        // Keep only the close snapshot, so recovery starts from the idle cut and replays SESSION_OPEN onward.
        try (Stream<Path> files = Files.list(snapshotDir())) {
            for (Path p : files.toList()) {
                if (!p.getFileName().toString().equals(SnapshotStore.fileName(CLOSE_SEQ))) Files.delete(p);
            }
        }

        JournaledVenue again = JournaledVenue.create(config(), JournaledPipeline.Seams.NONE);
        try {
            assertEquals(CLOSE_SEQ, again.pipeline().recoveredSnapshotSeq());
            again.start();
            assertEquals(LAST_SEQ - CLOSE_SEQ, again.pipeline().replayedCommands(), "SESSION_OPEN onward replayed");
            assertEquals(LAST_SEQ, again.pipeline().appliedSeq());
            assertEquals(engineState, EngineStates.describe(again.engine()), "resting orders");
            assertEquals(session, again.pipeline().session(), "session state and business date");
            assertEquals(publishedSeq, again.pipeline().publishedSeq(), "EXEC seq");

            JsonNode restartedL3 = l3Snapshot(again.pipeline().l3Publisher());
            assertEquals(liveL3.get("bids").toString(), restartedL3.get("bids").toString(), "L3 bids");
            assertEquals(liveL3.get("asks").toString(), restartedL3.get("asks").toString(), "L3 asks");
            long resting = engineState.size() - 1;         // describe ends with the trade id counter
            assertEquals(6, resting);
            assertEquals(1 + resting, restartedL3.get("seq").asLong(),
                    "the RESET image: RESET, then one ADD per resting order");
        } finally {
            again.close();
        }
    }

    @Test
    void recoveryReplayMakesNoIdleCallBeforeTheAgentStarts() throws Exception {
        JournaledVenue first = JournaledVenue.create(root);
        OrderGateway gateway = first.gateway(RecoveryScenario.countingClock(1_000L));
        first.start();
        first.sessionController(gateway).open(DAY);
        for (int i = 1; i <= 20; i++) {
            gateway.onFrame(FixMessages.limit(i, i % 2 == 0 ? '1' : '2', i % 2 == 0 ? "99.00" : "101.00", 1));
        }
        await(() -> first.pipeline().appliedSeq() == 21, "21 commands applied");
        first.close();
        RecoveryScenario.deleteTree(snapshotDir());   // the next start replays the whole journal

        Counting[] tap = new Counting[1];
        JournaledVenue again = JournaledVenue.create(config(), new JournaledPipeline.Seams(null, null, null,
                RetentionTiming.ON_REQUEST, scheduler -> tap[0] = new Counting(scheduler)));
        try {
            again.start();
            assertEquals(21, again.pipeline().replayedCommands());
            tap[0].awaitIdleCycles(1);
            assertEquals(21, tap[0].appliedAtFirstIdle.get(),
                    "the first idle cycle ran after every replayed command, so never during replay");
            assertEquals(21, tap[0].applied.get(), "no live command since");
        } finally {
            again.close();
        }
    }

    /** An L3 join snapshot from the venue's L3 publisher, through a probe channel. */
    private static JsonNode l3Snapshot(L3Publisher publisher) throws IOException {
        EmbeddedChannel probe = new EmbeddedChannel(DefaultChannelId.newInstance());
        long served = publisher.snapshotsServed();
        publisher.subscribe(probe);
        await(() -> publisher.snapshotsServed() > served, "the L3 snapshot served");
        TextWebSocketFrame frame = probe.readOutbound();
        assertNotNull(frame, "the snapshot frame");
        try {
            return MAPPER.readTree(frame.text());
        } finally {
            frame.release();
            publisher.unsubscribe(probe);
        }
    }
}
