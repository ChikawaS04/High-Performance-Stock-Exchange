package risk;

import event.CapturingExecutionHandler.Observed;
import event.ExecutionEvent;
import event.ExecutionEventType;
import gateway.OrderGateway;
import integration.JournaledVenue;
import journal.Journal;
import journal.OutboundRecordings;
import model.Side;
import model.TimeInForce;
import net.JsonToFix;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static risk.RiskCrashChild.*;

/**
 * A hard kill with the risk stage (P24-6): {@link RiskCrashChild} is killed at a seeded point of its order stream, with
 * no shutdown and no snapshot. The venue restarts on the same data, recovery hands the stage the orders left resting,
 * and the stage is given each firm's wallet plus the fills recorded up to the kill (what the rebuild would send).
 * After the events replay regenerated have reached it, the stage's cash, position and reservations equal what this
 * test computes on its own: the whole outbound recording read back, and the engine's resting orders.
 *
 * <p>Each case takes about 15 s: the dead child's driver heartbeat holds the first launch for 11 s.
 */
class RiskHardKillTest {

    @TempDir
    Path root;

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for " + what);
            LockSupport.parkNanos(1_000_000L);
        }
    }

    /** Starts the child, kills it hard once it has sent {@code killAfter} frames. */
    private void killChild(long seed, int killAfter) throws Exception {
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                RiskCrashChild.class.getName(), root.toString(), Long.toString(seed));
        Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
        List<String> output = Collections.synchronizedList(new ArrayList<>());
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) output.add(line);
            } catch (IOException ignored) {
                // closes when the child dies
            }
        }, "risk-crash-child-output");
        reader.setDaemon(true);
        reader.start();
        try {
            String mark = "SENT " + killAfter;
            await("the child to send " + killAfter + " frames", () -> {
                synchronized (output) {
                    return output.contains(mark) || !child.isAlive();
                }
            });
            synchronized (output) {
                assertTrue(output.contains(mark), String.join("\n", output));
            }
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "the child died");
        }
    }

    /** Cash and position moved by fills, per firm, summed here from the events themselves. */
    private static Map<Long, long[]> sums(List<Observed> events, long throughSeq) {
        Map<Long, long[]> sums = new HashMap<>();
        sums.put(A, new long[2]);
        sums.put(B, new long[2]);
        long last = 0L;
        for (Observed e : events) {
            if (e.seq() > throughSeq) break;
            assertEquals(last + 1L, e.seq(), "the recording is contiguous");
            last = e.seq();
            if (!fill(e.eventType())) continue;
            long value = e.price() * e.filledQuantity();
            move(sums, e.aggressorParticipantId(), e.aggressorSide() == Side.BUY, value, e.filledQuantity());
            move(sums, e.passiveParticipantId(), e.aggressorSide() != Side.BUY, value, e.filledQuantity());
        }
        return sums;
    }

    /** A trade: the engine names one fill event ORDER_FILLED or ORDER_PARTIALLY_FILLED by the aggressor's remainder. */
    private static boolean fill(ExecutionEventType type) {
        return type == ExecutionEventType.ORDER_FILLED || type == ExecutionEventType.ORDER_PARTIALLY_FILLED;
    }

    private static void move(Map<Long, long[]> sums, long participant, boolean buys, long value, long quantity) {
        long[] s = sums.get(participant);
        if (s == null) return;   // the house
        s[0] += buys ? -value : value;
        s[1] += buys ? quantity : -quantity;
    }

    @ParameterizedTest
    @CsvSource({"11, 700", "23, 2600", "37, 5300"})
    void afterAHardKillTheStageHoldsWhatTheJournalAndTheBookSay(long seed, int killAfter) throws Exception {
        killChild(seed, killAfter);

        // What the rebuild would read: the fills recorded before the kill, read here by another reader.
        List<Observed> beforeRestart;
        try (Journal journal = Journal.launchRetryingOnce(JournaledVenue.config(root), Journal.CRASH_RETRY_DELAY_MS)) {
            beforeRestart = OutboundRecordings.readAll(journal);
        }
        long recorded = beforeRestart.isEmpty() ? 0L : beforeRestart.get(beforeRestart.size() - 1).seq();
        Map<Long, long[]> scanned = sums(beforeRestart, recorded);

        Map<Long, String> held = new HashMap<>();
        Map<Long, String> expected = new HashMap<>();
        try (JournaledVenue venue = JournaledVenue.create(root)) {
            RiskStage stage = venue.riskStage(() -> PX);
            OrderGateway gateway = JournaledVenue.gateway(stage, () -> 1L);
            venue.start();
            ExposureHistory history = venue.pipeline().exposureHistory();
            assertEquals(recorded, history.throughSeq(), "L is the recording's end at the restart");
            long[][] viaScan = {new long[2], new long[2]};
            history.scan(0L, e -> scanMove(viaScan, e));
            assertArrayEquals(scanned.get(A), viaScan[0], "the stage's own scan agrees for A");
            assertArrayEquals(scanned.get(B), viaScan[1], "the stage's own scan agrees for B");

            for (long firm : new long[]{A, B}) {
                long[] s = scanned.get(firm);
                assertTrue(stage.offer(new RiskUpdate.Open(firm, true, RiskOrders.wide(), CASH + s[0], SHARES + s[1])));
            }
            gateway.onFrame(JsonToFix.orderCancelRequest(9_999_999L, 1L));   // a probe: the stage applied the Opens first
            await("the probe", () -> venue.pipeline().appliedSeq() == venue.pipeline().journaledSeq()
                    && stage.isDrained() && venue.outbound().getRingBuffer().getMinimumGatingSequence()
                    == venue.outbound().getRingBuffer().getCursor() && venue.pipeline().publishedSeq() > recorded);
            await("the events", () -> venue.outbound().getRingBuffer().getMinimumGatingSequence()
                    == venue.outbound().getRingBuffer().getCursor());
            for (long firm : new long[]{A, B}) held.put(firm, state(stage.book().exposure(firm)));
            assertEquals(0, stage.brokenAccounts());

            Map<Long, long[]> resting = new HashMap<>();   // reserved cash, open buys, open sells, open orders
            venue.engine().visitResting((o, pegged) -> {
                long[] r = resting.computeIfAbsent(o.getParticipantID(), k -> new long[4]);
                assertFalse(pegged);
                assertSame(TimeInForce.GTC, o.getTimeInForce());
                if (o.getSide() == Side.BUY) {
                    r[0] += o.getPrice() * o.getQuantity();
                    r[1] += o.getQuantity();
                } else {
                    r[2] += o.getQuantity();
                }
                r[3]++;
            });
            venue.close();
            List<Observed> all;
            try (Journal journal = Journal.launchRetryingOnce(JournaledVenue.config(root), 0L)) {
                all = OutboundRecordings.readAll(journal);
            }
            Map<Long, long[]> fills = sums(all, Long.MAX_VALUE);
            for (long firm : new long[]{A, B}) {
                long[] f = fills.get(firm);
                long[] r = resting.getOrDefault(firm, new long[4]);
                expected.put(firm, "cash " + (CASH + f[0]) + ", position " + (SHARES + f[1]) + ", reserved " + r[0]
                        + ", open buys " + r[1] + ", open sells " + r[2] + ", open orders " + r[3]);
            }
        }
        assertEquals(expected.get(A), held.get(A), "firm A, seed " + seed + ", killed after " + killAfter);
        assertEquals(expected.get(B), held.get(B), "firm B, seed " + seed + ", killed after " + killAfter);
    }

    private static void scanMove(long[][] sums, ExecutionEvent e) {
        if (!fill(e.eventType)) return;
        long value = e.price * e.filledQuantity;
        boolean aggressorBuys = e.aggressorSide == Side.BUY;
        if (e.aggressorParticipantId == A || e.aggressorParticipantId == B) {
            long[] s = sums[e.aggressorParticipantId == A ? 0 : 1];
            s[0] += aggressorBuys ? -value : value;
            s[1] += aggressorBuys ? e.filledQuantity : -e.filledQuantity;
        }
        if (e.passiveParticipantId == A || e.passiveParticipantId == B) {
            long[] s = sums[e.passiveParticipantId == A ? 0 : 1];
            s[0] += aggressorBuys ? value : -value;
            s[1] += aggressorBuys ? -e.filledQuantity : e.filledQuantity;
        }
    }

    private static String state(Exposure x) {
        assertNotNull(x);
        assertTrue(x.loaded);
        assertFalse(x.broken);
        return "cash " + x.cash + ", position " + x.position + ", reserved " + x.reservedCash + ", open buys "
                + x.openBuyQuantity + ", open sells " + x.openSellQuantity + ", open orders " + x.openOrders;
    }
}
