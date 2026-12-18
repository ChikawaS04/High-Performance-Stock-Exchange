package engine;

import com.lmax.disruptor.RingBuffer;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.OrderEvent;
import event.OrderEventFactory;
import gateway.OrderGateway;
import integration.FixMessages;
import model.Side;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An owner adds no allocation per command (P24-3, SRS §5.1). Two sides run one command mix, one cycle of each in
 * turn and alternating which goes first, so a JIT state change mid-test lands on both alike (CLAUDE.md,
 * "Allocation tests and the JIT"): the house with no trader, which is every command before P24-3, and two firms
 * with traders. The gateway's stamped path is measured the same way and, allocating nothing itself, also
 * against zero.
 */
class OwnerAllocationTest {

    private static final int WARMUP_CYCLES = 10_000;
    private static final int MEASURED_CYCLES = 4_000;
    private static final int COMMANDS_PER_CYCLE = 5;
    private static final long SLACK_BYTES = 1_024;
    private static final long PX = 1_500_000L;

    private static final class Venue {
        final MatchingEngine engine = new MatchingEngine();
        final RingBuffer<ExecutionEvent> outbound =
                RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1024);
        final MatchingEngineHandler handler = new MatchingEngineHandler(engine, outbound);
        final OrderEvent rest = L3Rings.limit(0, Side.SELL, PX, 50, 1);
        final OrderEvent more = L3Rings.limit(0, Side.SELL, PX, 50, 1);
        final OrderEvent take = L3Rings.limit(0, Side.BUY, PX, 70, 1);
        final OrderEvent cancel = L3Rings.cancel(0, 0, 1);
        final OrderEvent unknown = L3Rings.cancel(0, 0, 1);
        long seq;

        Venue(long maker, long makerTrader, long taker, long takerTrader) {
            engine.setExecutionListener(handler);
            Sessions.open(handler);
            for (OrderEvent e : new OrderEvent[] {rest, more, cancel}) own(e, maker, makerTrader);
            for (OrderEvent e : new OrderEvent[] {take, unknown}) own(e, taker, takerTrader);
        }

        private static void own(OrderEvent e, long participant, long trader) {
            e.participantId = participant;
            e.traderId = trader;
        }

        /** Two sells rest, one buy fills the first and part of the second, whose rest is cancelled; one reject. */
        void cycle() {
            command(rest);
            command(more);
            cancel.originalOrderId = seq;
            unknown.originalOrderId = seq;
            command(take);
            command(cancel);
            command(unknown);
        }

        private void command(OrderEvent e) {
            e.orderId = seq + 1;
            handler.onCommand(e, ++seq);
        }
    }

    private static final class Gate {
        final RingBuffer<OrderEvent> ring = RingBuffer.createSingleProducer(new OrderEventFactory(), 1024);
        final OrderGateway gateway = new OrderGateway(ring, () -> 1L);
        final byte[] order = FixMessages.limit(10, '1', "150.00", 5);
        final byte[] cancel = FixMessages.cancel(11, 10);
    }

    @Test
    void ownersAddNoAllocationInTheEngine() {
        Venue house = new Venue(1L, -1L, 1L, -1L);
        Venue firms = new Venue(1_001L, 501L, 1_002L, 502L);
        long[] bytes = measure(house::cycle, firms::cycle);

        ExecutionEvent last = firms.outbound.get(firms.outbound.getCursor());
        assertEquals(1_002L, last.ownerParticipantId);
        long commands = (long) MEASURED_CYCLES * COMMANDS_PER_CYCLE;
        System.out.println("OwnerAllocationTest: engine, " + commands + " commands, house " + bytes[0] + " B, firms "
                + bytes[1] + " B, difference " + (bytes[1] - bytes[0]) + " B");
        assertTrue(bytes[1] - bytes[0] < SLACK_BYTES, "owners added " + (bytes[1] - bytes[0]) + " bytes over " + commands);
    }

    @Test
    void stampingAnOwnerAllocatesNothingInTheGateway() {
        Gate house = new Gate();
        Gate firms = new Gate();
        long[] bytes = measure(() -> {
            house.gateway.onFrame(house.order);
            house.gateway.onFrame(house.cancel);
        }, () -> {
            firms.gateway.onFrame(firms.order, 1_001L, 501L);
            firms.gateway.onFrame(firms.cancel, 1_001L, 501L);
        });
        OrderEvent last = firms.ring.get(firms.ring.getCursor());
        assertEquals(1_001L, last.participantId);
        assertEquals(501L, last.traderId);
        System.out.println("OwnerAllocationTest: gateway, " + 2 * MEASURED_CYCLES + " frames, house " + bytes[0]
                + " B, stamped " + bytes[1] + " B");
        assertTrue(bytes[1] - bytes[0] < SLACK_BYTES, "stamping added " + (bytes[1] - bytes[0]) + " bytes");
        assertTrue(bytes[1] < SLACK_BYTES, "the stamped gateway path allocated " + bytes[1] + " bytes");
    }

    /** {@code {first, second}} bytes over the measured cycles, interleaved, the first of each pair alternating. */
    private static long[] measure(Runnable first, Runnable second) {
        com.sun.management.ThreadMXBean counter = counter();
        for (int i = 0; i < WARMUP_CYCLES; i++) {
            first.run();
            second.run();
        }
        long[] bytes = new long[2];
        for (int i = 0; i < MEASURED_CYCLES; i++) {
            if ((i & 1) == 0) {
                bytes[0] += cycle(counter, first);
                bytes[1] += cycle(counter, second);
            } else {
                bytes[1] += cycle(counter, second);
                bytes[0] += cycle(counter, first);
            }
        }
        return bytes;
    }

    private static long cycle(com.sun.management.ThreadMXBean counter, Runnable side) {
        long before = counter.getCurrentThreadAllocatedBytes();
        side.run();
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
