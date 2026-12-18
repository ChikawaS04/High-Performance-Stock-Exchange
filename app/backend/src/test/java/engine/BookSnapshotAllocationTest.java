package engine;

import com.lmax.disruptor.RingBuffer;
import event.BookSnapshotEvent;
import event.BookSnapshotEventFactory;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.OrderEvent;
import event.OrderEventType;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * P22-5 (D6): at the default 500-level capacity, publishing a book snapshot allocates nothing
 * (SRS §5.1), with a book deeper than the cap on both sides so every publish copies the full
 * capacity. Same method and slack as EngineAgentAllocationTest: the per-thread allocation counter
 * around the measured calls only, after a warm-up long enough for C2 to compile the walk.
 */
class BookSnapshotAllocationTest {

    private static final int WARMUP = 50_000;
    private static final int MEASURED = 100_000;
    private static final long SLACK_BYTES = 1_024;
    private static final int BOOK_LEVELS = 600;   // deeper than the 500 cap on both sides
    private static final long UNKNOWN_ID = 999_999_999L;

    @Test
    void snapshotIntoAFullDefaultCarrierAllocatesNothing() {
        com.sun.management.ThreadMXBean counter = counter();
        MatchingEngine engine = BookSnapshotDepthTest.bookOf(BOOK_LEVELS);
        BookSnapshotEvent slot = new BookSnapshotEvent();

        for (int i = 0; i < WARMUP; i++) engine.snapshotInto(slot, slot.capacity);
        long before = counter.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < MEASURED; i++) engine.snapshotInto(slot, slot.capacity);
        long allocated = counter.getCurrentThreadAllocatedBytes() - before;

        assertEquals(500, slot.bidLevelCount);
        assertEquals(500, slot.askLevelCount);
        assertTrue(allocated < SLACK_BYTES, "snapshotInto allocated " + allocated + " bytes over " + MEASURED + " calls");
    }

    /**
     * The whole handler path, an unknown cancel and its BOOK publish, measured on a 600-level book
     * and on an empty one. The unknown cancel itself allocates 24 B (a boxed id in
     * {@code MatchingEngine.cancelOrder}, recorded at P15-13, not this step's), the same on both
     * books, so the difference is what copying 500 levels a side into the slot costs: nothing.
     */
    @Test
    void theHandlersPublishAtTheDefaultCapacityAddsNoAllocation() {
        com.sun.management.ThreadMXBean counter = counter();
        long deep = handlerPathBytes(counter, BookSnapshotDepthTest.bookOf(BOOK_LEVELS), 500);
        long empty = handlerPathBytes(counter, new MatchingEngine(), 0);

        assertTrue(deep - empty < SLACK_BYTES, "copying 500 levels a side added " + (deep - empty)
                + " bytes over " + MEASURED + " commands (deep " + deep + ", empty " + empty + ")");
    }

    /** Bytes the measured commands allocated; checks the last BOOK carried {@code levels} a side. */
    private static long handlerPathBytes(com.sun.management.ThreadMXBean counter, MatchingEngine engine, int levels) {
        // No consumers, so no gating sequence: the producer never waits (as EngineRejectPathBenchmark).
        RingBuffer<ExecutionEvent> outbound = RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1024);
        RingBuffer<BookSnapshotEvent> snapshots =
                RingBuffer.createSingleProducer(new BookSnapshotEventFactory(), 1024);
        MatchingEngineHandler handler = new MatchingEngineHandler(engine, outbound, snapshots);
        engine.setExecutionListener(handler);
        Sessions.open(handler);
        OrderEvent cancel = unknownCancel();

        long seq = 0;
        for (int i = 0; i < WARMUP; i++) handler.onCommand(cancel, ++seq);
        long before = counter.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < MEASURED; i++) handler.onCommand(cancel, ++seq);
        long allocated = counter.getCurrentThreadAllocatedBytes() - before;

        BookSnapshotEvent last = snapshots.get(snapshots.getCursor());
        assertEquals(500, last.capacity);
        assertEquals(levels, last.bidLevelCount);
        assertEquals(levels, last.askLevelCount);
        return allocated;
    }

    private static com.sun.management.ThreadMXBean counter() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        assumeTrue(bean instanceof com.sun.management.ThreadMXBean, "per-thread allocation counter not available");
        com.sun.management.ThreadMXBean counter = (com.sun.management.ThreadMXBean) bean;
        assumeTrue(counter.isThreadAllocatedMemorySupported(), "per-thread allocation counter not supported");
        counter.setThreadAllocatedMemoryEnabled(true);
        return counter;
    }

    /** A cancel of an order that never existed: rejected, so the book is unchanged and a BOOK still goes out. */
    private static OrderEvent unknownCancel() {
        OrderEvent e = new OrderEvent();
        e.eventType = OrderEventType.CANCEL_ORDER;
        e.participantId = 1L;
        e.orderId = 1L;
        e.side = null;
        e.price = -1L;
        e.quantity = -1L;
        e.timestamp = 1L;
        e.originalOrderId = UNKNOWN_ID;
        return e;
    }
}
