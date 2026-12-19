package engine;

import com.lmax.disruptor.RingBuffer;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.OrderEvent;
import event.OrderEventFactory;
import gateway.OrderGateway;
import integration.FixMessages;
import model.Order;
import model.Side;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.HashMap;
import java.util.Map;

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
        final MatchingEngine engine;
        final RingBuffer<ExecutionEvent> outbound =
                RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1024);
        final MatchingEngineHandler handler;
        final OrderEvent rest = L3Rings.limit(0, Side.SELL, PX, 50, 1);
        final OrderEvent more = L3Rings.limit(0, Side.SELL, PX, 50, 1);
        final OrderEvent take = L3Rings.limit(0, Side.BUY, PX, 70, 1);
        final OrderEvent cancel = L3Rings.cancel(0, 0, 1);
        final OrderEvent unknown = L3Rings.cancel(0, 0, 1);
        long seq;

        Venue(long maker, long makerTrader, long taker, long takerTrader) {
            this(new OpenOrderIndex(), maker, makerTrader, taker, takerTrader);
        }

        Venue(OpenOrderIndex index, long maker, long makerTrader, long taker, long takerTrader) {
            engine = new MatchingEngine(index);
            handler = new MatchingEngineHandler(engine, outbound);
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

    /** The index the engine had before P24-4: a HashMap by boxed client order id, whoever owns the order. */
    private static final class MapIndex extends OpenOrderIndex {
        private final Map<Long, Order> orders = new HashMap<>();

        @Override
        Order get(long participantId, long orderId) {
            return orders.get(orderId);
        }

        @Override
        boolean add(Order order) {
            return orders.putIfAbsent(order.getOrderID(), order) == null;
        }

        @Override
        Order remove(long participantId, long orderId) {
            return orders.remove(orderId);
        }

        @Override
        boolean isEmpty() {
            return orders.isEmpty();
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

    /**
     * The engine per NEW and per CANCEL with the index it had and the one it has (P24-4, SRS §5.1). The book holds
     * 2,000 other orders, so the ids are past the small values the JVM keeps boxed and the level stays open.
     */
    @Test
    void theIndexAddsNoAllocationAndTheMapDid() {
        for (String command : new String[] {"NEW", "CANCEL", "CANCEL of an unknown id"}) {
            Venue map = filled(new MapIndex());
            Venue index = filled(new OpenOrderIndex());
            long[] bytes = measureOf(command, map, index);
            System.out.println("OwnerAllocationTest: engine per " + command + ", HashMap "
                    + bytes[0] / (double) MEASURED_CYCLES + " B, OpenOrderIndex " + bytes[1] / (double) MEASURED_CYCLES
                    + " B over " + MEASURED_CYCLES);
            assertTrue(bytes[1] - bytes[0] < SLACK_BYTES, command + ": the index allocates more than the map did");
        }
        // The index alone, with nothing of the book: at its high, it allocates nothing at all.
        OpenOrderIndex alone = new OpenOrderIndex();
        Order order = new Order(123_456L, 1L, Side.SELL, 1, PX, 1_001L);
        long[] bytes = measure(() -> { }, () -> {
            alone.add(order);
            alone.get(1_001L, 123_456L);
            alone.remove(1_002L, 123_456L);
            alone.remove(1_001L, 123_456L);
        });
        assertTrue(bytes[1] - bytes[0] < SLACK_BYTES, "the index allocated " + bytes[1] + " bytes");
    }

    private static Venue filled(OpenOrderIndex index) {
        Venue v = new Venue(index, 1L, -1L, 1L, -1L);
        v.seq = 10_000;
        for (int i = 0; i < 2_000; i++) v.command(v.rest);
        return v;
    }

    /** {@link #measure}, but only the named command of each NEW and CANCEL pair is counted. */
    private static long[] measureOf(String command, Venue first, Venue second) {
        com.sun.management.ThreadMXBean counter = counter();
        long[] bytes = new long[2];
        for (int i = 0; i < WARMUP_CYCLES + MEASURED_CYCLES; i++) {
            for (int turn = 0; turn < 2; turn++) {
                int side = (i + turn) & 1;
                Venue v = side == 0 ? first : second;
                long start = counter.getCurrentThreadAllocatedBytes();
                v.command(v.rest);
                long afterNew = counter.getCurrentThreadAllocatedBytes();
                v.cancel.originalOrderId = v.seq;
                v.unknown.originalOrderId = v.seq;
                v.command(v.cancel);
                long afterCancel = counter.getCurrentThreadAllocatedBytes();
                v.command(v.unknown);
                long end = counter.getCurrentThreadAllocatedBytes();
                if (i < WARMUP_CYCLES) continue;
                bytes[side] += switch (command) {
                    case "NEW" -> afterNew - start;
                    case "CANCEL" -> afterCancel - afterNew;
                    default -> end - afterCancel;
                };
            }
        }
        return bytes;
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
