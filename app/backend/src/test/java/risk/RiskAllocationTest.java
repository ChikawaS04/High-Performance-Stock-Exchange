package risk;

import com.lmax.disruptor.RingBuffer;
import com.sun.management.ThreadMXBean;
import event.ExecutionEvent;
import event.ExecutionEventType;
import event.OrderEvent;
import event.OrderEventFactory;
import gateway.CommandSink;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static risk.RiskOrders.*;

/**
 * The stage allocates nothing per command (P24-5, SRS 5.1). Paired and interleaved, one cycle of each side in turn
 * and alternating which goes first (CLAUDE.md, "Allocation tests and the JIT"): a command put straight onto the
 * inbound ring against the same command through the stage's work, for the house and for an external participant.
 */
class RiskAllocationTest {

    private static final int WARMUP_CYCLES = 20_000;
    private static final int MEASURED_CYCLES = 20_000;
    private static final long SLACK_BYTES = 1_024L;

    private static ThreadMXBean counter() {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assumeTrue(bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled());
        return bean;
    }

    private static long[] measure(Runnable first, Runnable second) {
        ThreadMXBean counter = counter();
        long[] bytes = new long[2];
        for (int i = 0; i < WARMUP_CYCLES + MEASURED_CYCLES; i++) {
            for (int turn = 0; turn < 2; turn++) {
                int side = (i + turn) & 1;
                long start = counter.getCurrentThreadAllocatedBytes();
                (side == 0 ? first : second).run();
                long used = counter.getCurrentThreadAllocatedBytes() - start;
                if (i >= WARMUP_CYCLES) bytes[side] += used;
            }
        }
        return bytes;
    }

    /** The stage's work for one NEW that rests and is cancelled, and one that fills, with the engine's answers. */
    private static final class Checked {
        final RingBuffer<OrderEvent> ring = RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024);
        final CommandSink sink = CommandSink.ring(ring);
        final RiskBook book = new RiskBook(() -> PX, n -> { });
        final OrderEvent rests = limit(1L, Side.BUY, PX, 10L);
        final OrderEvent fills = order(FIRM, 2L, Side.SELL, PX, 10L, TimeInForce.IOC);
        final OrderEvent refused = limit(3L, Side.BUY, 5L * PX, 10L);
        final ExecutionEvent e = new ExecutionEvent();
        long seq;

        Checked() {
            book.apply(new RiskUpdate.Open(FIRM, true, limits(1_000L, 1_000_000_000_000L, 1_000, 100, -1L),
                    1_000_000_000_000L, 1_000_000_000L));
        }

        private void pass(OrderEvent order) {
            assertNull(book.check(order));
            book.reserve(order, ++seq);
            sink.publish(order, null);
        }

        private void answer(ExecutionEventType type, long id, long owner) {
            e.eventType = type;
            e.commandSeq = seq;
            e.orderId = id;
            e.ownerParticipantId = owner;
            book.onEvent(e);
        }

        void cycle() {
            pass(rests);
            answer(ExecutionEventType.ORDER_ACCEPTED, 1L, FIRM);
            pass(fills);
            e.price = PX;
            e.filledQuantity = 10L;
            e.aggressorSide = Side.SELL;
            e.aggressorParticipantId = FIRM;
            e.aggressorOrderId = 2L;
            e.passiveParticipantId = FIRM;
            e.passiveOrderId = 1L;
            answer(ExecutionEventType.ORDER_FILLED, 2L, FIRM);
            if (book.check(refused) != RiskReason.PRICE_COLLAR) throw new AssertionError("not refused");
            pass(rests);
            answer(ExecutionEventType.ORDER_ACCEPTED, 1L, FIRM);
            seq++;
            answer(ExecutionEventType.ORDER_CANCELLED, 1L, FIRM);
        }
    }

    @Test
    void checkingAndReservingAllocateNothing() {
        RingBuffer<OrderEvent> ring = RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024);
        CommandSink direct = CommandSink.ring(ring);
        Checked checked = new Checked();
        long[] bytes = measure(() -> {
            direct.publish(checked.rests, null);
            direct.publish(checked.fills, null);
            direct.publish(checked.rests, null);
        }, checked::cycle);
        System.out.println("RiskAllocationTest: " + MEASURED_CYCLES + " cycles of 3 orders, direct " + bytes[0]
                + " B, checked and reserved " + bytes[1] + " B");
        assertTrue(bytes[1] - bytes[0] < SLACK_BYTES, "the checks added " + (bytes[1] - bytes[0]) + " B");
    }

    /** P24-7a-2: with a firm halted, a withdrawal held and the demo being reset, an order costs the same: nothing. */
    @Test
    void haltsHoldsAndTheDemosResetAddNothingToAnOrder() {
        Checked plain = new Checked();
        Checked busy = new Checked();
        busy.book.resetDemo(2L);
        busy.book.closeDemo(20261102);
        assertTrue(busy.book.newStatus(1002L, 5L));
        busy.book.halt(1002L);
        busy.book.hold(FIRM, java.util.UUID.randomUUID(), PX, 1L);
        long[] bytes = measure(plain::cycle, busy::cycle);
        System.out.println("RiskAllocationTest: " + MEASURED_CYCLES + " cycles of 3 orders, without halts and holds "
                + bytes[0] + " B, with them " + bytes[1] + " B");
        assertTrue(bytes[1] - bytes[0] < SLACK_BYTES, "they added " + (bytes[1] - bytes[0]) + " B");
    }

    /** The gateway's side of the stage: a publish through it against a publish onto the ring. */
    @Test
    void publishingThroughTheStageAllocatesNothing() {
        RingBuffer<OrderEvent> ring = RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024);
        CommandSink direct = CommandSink.ring(ring);
        RiskStage stage = new RiskStage(RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024),
                RingBuffer.createSingleProducer(new event.ExecutionEventFactory(), 1_024), 0L, () -> PX,
                (c, t) -> { });
        stage.start();
        try {
            OrderEvent house = order(HOUSE, 1L, Side.BUY, PX, 1L, TimeInForce.GTC);
            long[] bytes = measure(() -> direct.publish(house, null), () -> stage.publish(house, null));
            System.out.println("RiskAllocationTest: " + MEASURED_CYCLES + " publishes, direct " + bytes[0]
                    + " B, through the stage " + bytes[1] + " B");
            assertTrue(bytes[1] - bytes[0] < SLACK_BYTES, "the stage added " + (bytes[1] - bytes[0]) + " B");
        } finally {
            assertTrue(stage.stop(10_000L));
        }
    }

    /** The stage's own thread, over the real rings and poller, after its warm-up. */
    @Test
    void theStageThreadAllocatesNothingPerCommand() {
        ThreadMXBean counter = counter();
        RingBuffer<OrderEvent> inbound = RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024);
        RiskStage stage = new RiskStage(inbound,
                RingBuffer.createSingleProducer(new event.ExecutionEventFactory(), 1_024), 0L, () -> PX,
                (c, t) -> { });
        stage.start();
        try {
            long thread = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().equals(RiskStage.THREAD_NAME) && t.isAlive())
                    .mapToLong(Thread::threadId).max().orElseThrow();
            OrderEvent house = order(HOUSE, 1L, Side.BUY, PX, 1L, TimeInForce.GTC);
            OrderEvent unknown = limit(2L, Side.BUY, PX, 1L);   // checked and refused: no account
            run(stage, house, unknown, 40_000);
            long before = counter.getThreadAllocatedBytes(thread);
            run(stage, house, unknown, 40_000);
            long used = counter.getThreadAllocatedBytes(thread) - before;
            System.out.println("RiskAllocationTest: the stage's thread, 80,000 commands, " + used + " B");
            assertTrue(used < 64L * SLACK_BYTES, "the stage's thread allocated " + used + " B, under 1 B a command");
        } finally {
            assertTrue(stage.stop(10_000L));
        }
    }

    private static void run(RiskStage stage, OrderEvent house, OrderEvent unknown, int pairs) {
        for (int i = 0; i < pairs; i++) {
            stage.publish(house, null);
            stage.publish(unknown, null);
        }
        while (!stage.isDrained()) Thread.onSpinWait();
    }
}
