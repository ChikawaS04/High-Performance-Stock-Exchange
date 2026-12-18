package engine;

import com.lmax.disruptor.BlockingWaitStrategy;
import event.BookSnapshotEvent;
import event.BookSnapshotEventFactory;
import event.CapturingExecutionHandler;
import event.CapturingSnapshotHandler;
import event.CapturingSnapshotHandler.Observed;
import event.OrderEvent;
import event.OrderEventType;
import event.OutboundPipeline;
import event.SnapshotPipeline;
import model.Order;
import model.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P22-5 (D6): the BOOK depth is a start-up setting. The carrier is preallocated at the configured
 * capacity, {@code snapshotInto} truncates at it from the inside out, and its work follows the
 * levels copied, never the capacity.
 */
class BookSnapshotDepthTest {

    private static final long BID_TOP = 10_000_000L;   // $1,000.00 in units of $0.0001
    private static final long ASK_BOTTOM = 10_000_100L;
    private static final long TICK = 100L;
    private static final long TS = 1L;

    // --- the carrier ---

    @Test
    void theDefaultCarrierHolds500LevelsASide() {
        BookSnapshotEvent s = new BookSnapshotEvent();
        assertEquals(500, BookSnapshotEvent.DEFAULT_DEPTH_LEVELS);
        assertEquals(500, s.capacity);
        for (long[] a : new long[][] {s.bidPrices, s.bidQtys, s.askPrices, s.askQtys}) {
            assertEquals(500, a.length);
        }
    }

    @Test
    void aConfiguredCarrierHoldsExactlyItsCapacity() {
        BookSnapshotEvent s = new BookSnapshotEvent(37);
        assertEquals(37, s.capacity);
        for (long[] a : new long[][] {s.bidPrices, s.bidQtys, s.askPrices, s.askQtys}) {
            assertEquals(37, a.length);
        }
        assertEquals(20, new BookSnapshotEvent(20).bidPrices.length);
        assertEquals(1_000, new BookSnapshotEvent(1_000).askQtys.length);
    }

    @Test
    void aCapacityOutsideTheRangeIsRefused() {
        for (int bad : new int[] {19, 1_001, 0, -1}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new BookSnapshotEvent(bad));
            assertTrue(e.getMessage().contains(String.valueOf(bad)), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> new BookSnapshotEventFactory(bad));
            assertThrows(IllegalArgumentException.class, () -> new SnapshotPipeline(new BlockingWaitStrategy(), bad));
        }
    }

    @Test
    void everyRingSlotHasTheConfiguredCapacity() {
        SnapshotPipeline configured = new SnapshotPipeline(new BlockingWaitStrategy(), 37);
        SnapshotPipeline defaults = new SnapshotPipeline();
        for (int i = 0; i < 1_024; i += 97) {
            assertEquals(37, configured.getRingBuffer().get(i).capacity);
            assertEquals(500, defaults.getRingBuffer().get(i).capacity);
        }
        assertEquals(37, new BookSnapshotEventFactory(37).newInstance().capacity);
        assertEquals(500, new BookSnapshotEventFactory().newInstance().capacity);
    }

    // --- level counts at a configured cap: 0, 1, cap and cap + 1 levels, both sides ---

    @ParameterizedTest
    @ValueSource(ints = {20, 37, 500})
    void levelCountsFollowTheBookUpToTheCap(int cap) {
        for (int levels : new int[] {0, 1, cap, cap + 1}) {
            MatchingEngine engine = bookOf(levels);
            BookSnapshotEvent s = new BookSnapshotEvent(cap);

            engine.snapshotInto(s, s.capacity);

            int expected = Math.min(levels, cap);
            assertEquals(expected, s.bidLevelCount, "bids, cap " + cap + ", book " + levels);
            assertEquals(expected, s.askLevelCount, "asks, cap " + cap + ", book " + levels);
            assertEquals(levels == 0 ? -1L : BID_TOP, s.bestBid);
            assertEquals(levels == 0 ? -1L : ASK_BOTTOM, s.bestAsk);
            for (int i = 0; i < expected; i++) {
                assertEquals(BID_TOP - i * TICK, s.bidPrices[i]);
                assertEquals(ASK_BOTTOM + i * TICK, s.askPrices[i]);
                assertEquals(i + 1L, s.bidQtys[i]);
                assertEquals(i + 1L, s.askQtys[i]);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {20, 37, 500})
    void aBookDeeperThanTheCapIsTruncatedFromTheInsideOut(int cap) {
        MatchingEngine engine = bookOf(cap + 1);
        BookSnapshotEvent s = new BookSnapshotEvent(cap);

        engine.snapshotInto(s, s.capacity);

        // The inside of the book is kept; only the one level beyond the cap, the worst, is dropped.
        assertEquals(BID_TOP, s.bidPrices[0]);
        assertEquals(BID_TOP - (cap - 1) * TICK, s.bidPrices[cap - 1]);
        assertEquals(ASK_BOTTOM, s.askPrices[0]);
        assertEquals(ASK_BOTTOM + (cap - 1) * TICK, s.askPrices[cap - 1]);
        assertEquals(BID_TOP, s.bestBid);
        assertEquals(ASK_BOTTOM, s.bestAsk);
    }

    @Test
    void aCallerAskingForMoreThanTheCapacityIsClampedToIt() {
        MatchingEngine engine = bookOf(30);
        BookSnapshotEvent s = new BookSnapshotEvent(20);

        engine.snapshotInto(s, 500);   // the carrier, not the caller, bounds the copy

        assertEquals(20, s.bidLevelCount);
        assertEquals(20, s.askLevelCount);
    }

    // --- work follows the levels copied, never the capacity ---

    @Test
    void nothingPastTheCopiedLevelsIsClearedOrWritten() {
        final long sentinel = Long.MIN_VALUE + 7;
        BookSnapshotEvent s = new BookSnapshotEvent();
        for (long[] a : new long[][] {s.bidPrices, s.bidQtys, s.askPrices, s.askQtys}) {
            Arrays.fill(a, sentinel);
        }

        bookOf(3).snapshotInto(s, s.capacity);

        assertEquals(3, s.bidLevelCount);
        assertEquals(3, s.askLevelCount);
        for (long[] a : new long[][] {s.bidPrices, s.bidQtys, s.askPrices, s.askQtys}) {
            for (int i = 3; i < s.capacity; i++) {
                assertEquals(sentinel, a[i], "index " + i + " was touched");
            }
        }

        // A shallower book over the same slot: the counts govern, the stale third level stays put.
        bookOf(2).snapshotInto(s, s.capacity);
        assertEquals(2, s.bidLevelCount);
        assertEquals(2, s.askLevelCount);
        assertEquals(BID_TOP - 2 * TICK, s.bidPrices[2], "stale, by the slot-reuse contract");
        assertEquals(sentinel, s.bidPrices[3]);
    }

    // --- the handler publishes at the configured depth ---

    @Test
    void theHandlerPublishesAtTheRingsConfiguredDepth() {
        final int cap = 25;
        OutboundPipeline outbound = new OutboundPipeline();
        outbound.handleEventsWith(new CapturingExecutionHandler());
        outbound.start();
        CapturingSnapshotHandler snaps = new CapturingSnapshotHandler();
        SnapshotPipeline snapshots = new SnapshotPipeline(new BlockingWaitStrategy(), cap);
        snapshots.handleEventsWith(snaps);
        snapshots.start();
        try {
            MatchingEngine engine = new MatchingEngine();
            MatchingEngineHandler handler =
                    new MatchingEngineHandler(engine, outbound.getRingBuffer(), snapshots.getRingBuffer());
            engine.setExecutionListener(handler);
            Sessions.open(handler);

            final int levels = cap + 2;
            for (int i = 0; i < levels; i++) {
                handler.onEvent(newOrder(i + 1, BID_TOP - i * TICK), i, true);
            }

            List<Observed> obs = snaps.awaitAtLeast(levels, 5_000);
            Observed last = obs.get(levels - 1);
            assertEquals(cap, last.bidLevelCount());
            assertEquals(BID_TOP, last.bidPrices()[0]);
            assertEquals(BID_TOP - (cap - 1) * TICK, last.bidPrices()[cap - 1]);
            assertEquals(BID_TOP, last.bestBid());
        } finally {
            snapshots.shutdown();
            outbound.shutdown();
        }
    }

    // --- helpers ---

    /** A non-crossing book of {@code levels} levels a side, one tick apart, level i sized i + 1. */
    static MatchingEngine bookOf(int levels) {
        MatchingEngine engine = new MatchingEngine();
        long id = 1;
        for (int i = 0; i < levels; i++) {
            engine.addOrder(new Order(id++, TS, Side.BUY, i + 1, BID_TOP - i * TICK, 1L));
            engine.addOrder(new Order(id++, TS, Side.SELL, i + 1, ASK_BOTTOM + i * TICK, 1L));
        }
        return engine;
    }

    private static OrderEvent newOrder(long orderId, long price) {
        OrderEvent e = new OrderEvent();
        e.eventType = OrderEventType.NEW_ORDER;
        e.participantId = 1L;
        e.orderId = orderId;
        e.side = Side.BUY;
        e.price = price;
        e.quantity = 5;
        e.timestamp = TS;
        e.originalOrderId = -1L;
        return e;
    }
}
