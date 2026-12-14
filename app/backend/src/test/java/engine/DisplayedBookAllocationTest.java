package engine;

import com.lmax.disruptor.RingBuffer;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.L3Event;
import event.L3EventFactory;
import event.L3EventType;
import event.OrderEvent;
import model.OrdType;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * P23-1 (D5, amendment f): publishing L3 events adds no allocation. The engine's own add, fill and
 * cancel paths allocate (an Order per NEW, boxed map keys, a queue per new level: SRS §5.1), so the
 * cost of L3 is measured differentially: the same command cycle through a handler with an L3 ring and
 * through one without, the per-thread allocation counter around the measured commands only, after a
 * warm-up. The two venues are measured paired and interleaved, one cycle of each in turn, alternating
 * which goes first (P23-6): the engine's own allocation moves by about 72 B a cycle with the code the JIT
 * has compiled at that moment (288,000 B over the measured cycles), and in a busy full run that state
 * could change between two sequential windows, which failed this test twice. Interleaved, a change
 * lands on both venues alike. Every cycle exercises each event the engine emits: two ADDs, an iceberg
 * refresh (EXECUTE to 0, then ADD), a partial and a full EXECUTE, and a DELETE; the book is empty
 * again at the end of each cycle.
 */
class DisplayedBookAllocationTest {

    private static final int WARMUP_CYCLES = 10_000;
    private static final int MEASURED_CYCLES = 4_000;
    private static final int COMMANDS_PER_CYCLE = 5;
    private static final long SLACK_BYTES = 1_024;
    private static final long PX = 1_500_000L;

    /** One handler and its reusable command slots; ids and seqs advance, no command object is allocated. */
    private static final class Venue {
        final MatchingEngine engine = new MatchingEngine();
        final RingBuffer<L3Event> l3;
        final MatchingEngineHandler handler;
        final OrderEvent iceberg = L3Rings.newOrder(0, Side.SELL, PX, 200, TimeInForce.GTC, 100, OrdType.LIMIT, 1);
        final OrderEvent plain = L3Rings.limit(0, Side.SELL, PX, 50, 1);
        final OrderEvent sweep = L3Rings.limit(0, Side.BUY, PX, 130, 1);
        final OrderEvent finish = L3Rings.limit(0, Side.BUY, PX, 20, 1);
        final OrderEvent cancel = L3Rings.cancel(0, 0, 1);
        long seq;
        long l3Events;

        Venue(boolean withL3) {
            RingBuffer<ExecutionEvent> outbound = RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1024);
            this.l3 = withL3 ? RingBuffer.createSingleProducer(new L3EventFactory(), 1024) : null;
            this.handler = new MatchingEngineHandler(engine, outbound, null, l3);
            engine.setExecutionListener(handler);
            Sessions.open(handler);
            handler.beginReplay(0);
            handler.endReplay(false);
        }

        /** add iceberg, add plain, sweep (refresh + partial), finish (full fill), cancel the iceberg. */
        void cycle() {
            long icebergId = seq + 1;
            command(iceberg, icebergId);
            command(plain, seq + 1);
            command(sweep, seq + 1);
            command(finish, seq + 1);
            cancel.orderId = seq + 1;
            cancel.originalOrderId = icebergId;
            handler.onCommand(cancel, ++seq);
        }

        private void command(OrderEvent e, long id) {
            e.orderId = id;
            handler.onCommand(e, ++seq);
        }
    }

    @Test
    void publishingL3EventsAddsNoAllocation() {
        com.sun.management.ThreadMXBean counter = counter();
        Venue with = new Venue(true);
        Venue without = new Venue(false);

        for (int i = 0; i < WARMUP_CYCLES; i++) {
            with.cycle();
            without.cycle();
        }
        long[] bytes = measure(counter, with, without);
        long withBytes = bytes[0];
        long withoutBytes = bytes[1];
        long difference = withBytes - withoutBytes;
        long commands = (long) MEASURED_CYCLES * COMMANDS_PER_CYCLE;

        // Each cycle published exactly seven L3 events: ADD, ADD, EXECUTE, ADD (refresh), EXECUTE, EXECUTE, DELETE.
        long published = with.l3.getCursor() + 1;
        assertEquals(1 + 7L * (WARMUP_CYCLES + MEASURED_CYCLES), published, "RESET, then seven events a cycle");
        assertEquals(L3EventType.DELETE, with.l3.get(with.l3.getCursor()).type);
        assertTrue(commands >= 10_000);
        System.out.println("DisplayedBookAllocationTest: " + commands + " commands, with L3 " + withBytes
                + " B, without " + withoutBytes + " B, difference " + difference + " B");
        assertTrue(difference < SLACK_BYTES, "L3 publishing added " + difference + " bytes over " + commands
                + " commands (with " + withBytes + ", without " + withoutBytes + ")");
    }

    /**
     * The bytes each venue allocated over {@link #MEASURED_CYCLES} cycles, {@code {with, without}}: one cycle
     * of each in turn, the counter read around each, with the first of the pair alternating.
     */
    private static long[] measure(com.sun.management.ThreadMXBean counter, Venue with, Venue without) {
        long withBytes = 0;
        long withoutBytes = 0;
        for (int i = 0; i < MEASURED_CYCLES; i++) {
            if ((i & 1) == 0) {
                withBytes += cycleBytes(counter, with);
                withoutBytes += cycleBytes(counter, without);
            } else {
                withoutBytes += cycleBytes(counter, without);
                withBytes += cycleBytes(counter, with);
            }
        }
        return new long[] {withBytes, withoutBytes};
    }

    private static long cycleBytes(com.sun.management.ThreadMXBean counter, Venue venue) {
        long before = counter.getCurrentThreadAllocatedBytes();
        venue.cycle();
        return counter.getCurrentThreadAllocatedBytes() - before;
    }

    private static com.sun.management.ThreadMXBean counter() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        assumeTrue(bean instanceof com.sun.management.ThreadMXBean, "per-thread allocation counter not available");
        com.sun.management.ThreadMXBean counter = (com.sun.management.ThreadMXBean) bean;
        assumeTrue(counter.isThreadAllocatedMemorySupported(), "per-thread allocation counter not supported");
        counter.setThreadAllocatedMemoryEnabled(true);
        return counter;
    }
}
