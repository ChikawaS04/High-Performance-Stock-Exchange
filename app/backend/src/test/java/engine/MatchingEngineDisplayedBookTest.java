package engine;

import event.BookSnapshotEvent;
import event.L3EventType;
import model.OrdType;
import model.Order;
import model.Prices;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The engine's displayed-book events (P23-1, D1 and D4 as changed by P23-0): exactly one event per
 * displayed add, execute and cancel, naming the order only by its public reference; an iceberg shows
 * only its tip and refreshes as an execute to 0 then an add of the same reference at the back; a full
 * fill ends with its execute and no delete; pegs and IOC / FOK remainders produce nothing; and the
 * events fire after the execution report of the same change. A randomised flow checks that the events
 * rebuild the engine's own queues and L2 exactly.
 */
class MatchingEngineDisplayedBookTest {

    private static final long PX = 1_500_000L;   // $150.00
    private static final long TICK = Prices.TICK;

    private MatchingEngine engine;
    private Recorder events;

    /** Both listeners into one list, so the order between execution reports and L3 changes shows. */
    private static final class Recorder implements ExecutionListener, DisplayedBookListener {
        final List<String> all = new ArrayList<>();
        final List<String> l3 = new ArrayList<>();

        @Override
        public void onFill(long aggressorOrderId, long passiveOrderId, long tradeId, long price, long filledQuantity,
                           long aggressorRemainingQuantity, Side aggressorSide, long aggressorParticipantId,
                           long passiveParticipantId) {
            all.add("FILL " + aggressorOrderId + "/" + passiveOrderId + " t" + tradeId + " x" + filledQuantity);
        }

        @Override
        public void onAccepted(long orderId, Side side, long price, long remainingQuantity) {
            all.add("ACK " + orderId);
        }

        @Override
        public void onExpired(long orderId, long expiredQuantity) {
            all.add("EXP " + orderId + " " + expiredQuantity);
        }

        @Override
        public void onDisplayedAdd(long ref, Side side, long price, long displayQty) {
            record("ADD r" + ref + " " + side + " " + price + " " + displayQty);
        }

        @Override
        public void onDisplayedExecute(long ref, Side side, long price, long executedQty, long tradeId) {
            record("EXECUTE r" + ref + " " + side + " " + price + " " + executedQty + " t" + tradeId);
        }

        @Override
        public void onDisplayedDelete(long ref, Side side, long price, long displayQty) {
            record("DELETE r" + ref + " " + side + " " + price + " " + displayQty);
        }

        private void record(String s) {
            all.add(s);
            l3.add(s);
        }
    }

    @BeforeEach
    void setUp() {
        engine = new MatchingEngine();
        events = new Recorder();
        engine.setExecutionListener(events);
        engine.setDisplayedBookListener(events);
    }

    /** An order whose public reference is 100 + its id, so the two can never be confused. */
    private static Order order(long id, Side side, long price, int qty, TimeInForce tif, int peak, OrdType type) {
        Order o = new Order(id, id, side, qty, price, 1L, tif, peak, type);
        o.assignPublicRef(100 + id);
        return o;
    }

    private void limit(long id, Side side, long price, int qty) {
        engine.addOrder(order(id, side, price, qty, TimeInForce.GTC, 0, OrdType.LIMIT));
    }

    private void iceberg(long id, Side side, long price, int qty, int peak) {
        engine.addOrder(order(id, side, price, qty, TimeInForce.GTC, peak, OrdType.LIMIT));
    }

    private void peg(long id, Side side, int qty, TimeInForce tif) {
        engine.addOrder(order(id, side, Prices.NA, qty, tif, 0, OrdType.PEG_MID));
    }

    private void limit(long id, Side side, long price, int qty, TimeInForce tif) {
        engine.addOrder(order(id, side, price, qty, tif, 0, OrdType.LIMIT));
    }

    @Test
    void aRestingLimitIsOneAddAfterItsAccepted() {
        limit(1, Side.BUY, PX, 100);

        assertEquals(List.of("ACK 1", "ADD r101 BUY " + PX + " 100"), events.all);
    }

    @Test
    void anIcebergShowsOnlyItsTip() {
        iceberg(1, Side.SELL, PX, 1_000, 100);

        assertEquals(List.of("ADD r101 SELL " + PX + " 100"), events.l3);
    }

    @Test
    void aPartialPassiveFillIsOneExecuteAfterItsFill() {
        limit(1, Side.SELL, PX, 100);
        events.all.clear();
        events.l3.clear();

        limit(2, Side.BUY, PX, 30);

        assertEquals(List.of("FILL 2/1 t1 x30", "EXECUTE r101 SELL " + PX + " 30 t1"), events.all);
    }

    @Test
    void aFullFillEndsWithItsExecuteAndNoDelete() {
        limit(1, Side.BUY, PX, 100);
        events.l3.clear();

        limit(2, Side.SELL, PX, 100);

        assertEquals(List.of("EXECUTE r101 BUY " + PX + " 100 t1"), events.l3);
        assertEquals(0, displayed().size());
    }

    @Test
    void anIcebergRefreshIsAnExecuteToZeroThenAnAddOfTheSameRefAtTheBack() {
        iceberg(1, Side.SELL, PX, 300, 100);
        limit(2, Side.SELL, PX, 50);
        events.all.clear();
        events.l3.clear();

        limit(3, Side.BUY, PX, 100);

        assertEquals(List.of("FILL 3/1 t1 x100", "EXECUTE r101 SELL " + PX + " 100 t1", "ADD r101 SELL " + PX + " 100"),
                events.all);
        assertEquals(List.of("SELL " + PX + " r102 50", "SELL " + PX + " r101 100"), displayed(),
                "the same reference, now behind the order that was queued after it");
    }

    @Test
    void theLastSliceOfAnIcebergEndsWithItsExecute() {
        iceberg(1, Side.SELL, PX, 150, 100);
        limit(2, Side.BUY, PX, 100);      // tip exhausted: refresh to the last 50
        events.l3.clear();

        limit(3, Side.BUY, PX, 50);

        assertEquals(List.of("EXECUTE r101 SELL " + PX + " 50 t2"), events.l3);
        assertEquals(0, displayed().size());
    }

    @Test
    void anAggressingIcebergRestsShowingItsTip() {
        limit(1, Side.SELL, PX, 50);
        events.all.clear();

        iceberg(2, Side.BUY, PX, 500, 100);

        assertEquals(List.of("FILL 2/1 t1 x50", "EXECUTE r101 SELL " + PX + " 50 t1", "ACK 2",
                "ADD r102 BUY " + PX + " 100"), events.all);
    }

    @Test
    void aCancelIsOneDeleteNamingTheDisplayedSize() {
        iceberg(1, Side.SELL, PX, 300, 100);
        limit(2, Side.BUY, PX, 40);       // the tip now shows 60
        events.l3.clear();

        assertTrue(engine.cancelOrder(1));

        assertEquals(List.of("DELETE r101 SELL " + PX + " 60"), events.l3);
    }

    @Test
    void anUnknownOrFilledCancelProducesNothing() {
        limit(1, Side.SELL, PX, 100);
        limit(2, Side.BUY, PX, 100);
        events.l3.clear();

        engine.cancelOrder(1);
        engine.cancelOrder(99);

        assertEquals(List.of(), events.l3);
    }

    @Test
    void pegsNeverProduceAnEvent() {
        peg(1, Side.BUY, 100, TimeInForce.GTC);    // no mid: both pegs rest
        peg(2, Side.SELL, 60, TimeInForce.GTC);
        assertEquals(List.of(), events.l3);

        limit(3, Side.BUY, PX - TICK, 10);          // a bid alone: still no mid
        limit(4, Side.SELL, PX + TICK, 10);         // a mid now: the pools cross head to head
        assertEquals(List.of("ADD r103 BUY " + (PX - TICK) + " 10", "ADD r104 SELL " + (PX + TICK) + " 10"), events.l3);
        assertTrue(events.all.stream().anyMatch(s -> s.startsWith("FILL 2/1")), "the pegs crossed");

        events.l3.clear();
        peg(5, Side.SELL, 10, TimeInForce.IOC);     // trades with the bid peg at the mid
        engine.cancelOrder(1);                      // a resting peg cancel
        assertEquals(List.of(), events.l3);
    }

    @Test
    void aLitAggressorThroughThePegPoolExecutesOnlyTheLitOrders() {
        limit(1, Side.BUY, PX - TICK, 10);
        limit(2, Side.SELL, PX + TICK, 10);
        peg(3, Side.SELL, 20, TimeInForce.GTC);
        events.l3.clear();

        limit(4, Side.BUY, PX + TICK, 25);          // 20 from the peg at the mid, then 5 lit

        assertEquals(List.of("EXECUTE r102 SELL " + (PX + TICK) + " 5 t2"), events.l3);
    }

    @Test
    void iocAndFokRemaindersNeverAdd() {
        limit(1, Side.SELL, PX, 50);
        events.l3.clear();

        limit(2, Side.BUY, PX, 80, TimeInForce.IOC);                 // 50 fills, 30 expires
        assertEquals(List.of("EXECUTE r101 SELL " + PX + " 50 t1"), events.l3);

        limit(3, Side.SELL, PX, 40);
        events.l3.clear();
        limit(4, Side.BUY, PX, 80, TimeInForce.FOK);                 // cannot fill: expires, book untouched
        limit(5, Side.BUY, PX, 30, TimeInForce.FOK);                 // fills completely
        peg(6, Side.BUY, 10, TimeInForce.IOC);                       // no mid: expires
        assertEquals(List.of("EXECUTE r103 SELL " + PX + " 30 t2"), events.l3);
        assertTrue(events.all.contains("EXP 2 30") && events.all.contains("EXP 4 80"));
    }

    @Test
    void aSweepExecutesEveryPassiveInQueueOrder() {
        limit(1, Side.SELL, PX, 10);
        limit(2, Side.SELL, PX, 20);
        limit(3, Side.SELL, PX + TICK, 30);
        events.l3.clear();

        limit(4, Side.BUY, PX + TICK, 45);

        assertEquals(List.of(
                "EXECUTE r101 SELL " + PX + " 10 t1",
                "EXECUTE r102 SELL " + PX + " 20 t2",
                "EXECUTE r103 SELL " + (PX + TICK) + " 15 t3"), events.l3);
    }

    @Test
    void visitDisplayedSkipsPegsAndKeepsQueueOrder() {
        limit(1, Side.BUY, PX, 10);
        limit(2, Side.BUY, PX, 20);
        limit(3, Side.BUY, PX - TICK, 30);
        limit(4, Side.SELL, PX + TICK, 40);
        peg(5, Side.BUY, 50, TimeInForce.GTC);

        assertEquals(List.of("BUY " + PX + " r101 10", "BUY " + PX + " r102 20", "BUY " + (PX - TICK) + " r103 30",
                "SELL " + (PX + TICK) + " r104 40"), displayed());
    }

    /**
     * Random lit, iceberg, peg, IOC, FOK and cancel commands. After each one, the L3 events so far,
     * applied to the reference model, give exactly the engine's queues (reference, size, order) and its
     * L2, and every event is accepted by the model's rules.
     */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5})
    void theEventsRebuildTheEnginesQueuesAndL2Exactly(long seed) {
        Random random = new Random(seed);
        L3Book book = new L3Book();
        engine.setDisplayedBookListener(new DisplayedBookListener() {
            @Override public void onDisplayedAdd(long r, Side s, long p, long q) { book.apply(L3EventType.ADD, r, s, p, q); }
            @Override public void onDisplayedExecute(long r, Side s, long p, long q, long t) { book.apply(L3EventType.EXECUTE, r, s, p, q); }
            @Override public void onDisplayedDelete(long r, Side s, long p, long q) { book.apply(L3EventType.DELETE, r, s, p, q); }
        });
        BookSnapshotEvent l2 = new BookSnapshotEvent(1_000);
        List<Long> ids = new ArrayList<>();
        int adds = 0;

        for (long id = 1; id <= 3_000; id++) {
            int roll = random.nextInt(100);
            if (roll < 15 && !ids.isEmpty()) {
                engine.cancelOrder(ids.get(random.nextInt(ids.size())));
            } else {
                Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
                long price = PX + (random.nextInt(11) - 5) * TICK;
                int qty = 1 + random.nextInt(300);
                if (roll < 25) {
                    engine.addOrder(order(id, side, Prices.NA, qty, TimeInForce.GTC, 0, OrdType.PEG_MID));
                } else if (roll < 35) {
                    engine.addOrder(order(id, side, price, qty, TimeInForce.IOC, 0, OrdType.LIMIT));
                } else if (roll < 40) {
                    engine.addOrder(order(id, side, price, qty, TimeInForce.FOK, 0, OrdType.LIMIT));
                } else if (roll < 55 && qty > 1) {
                    engine.addOrder(order(id, side, price, qty, TimeInForce.GTC, 1 + random.nextInt(qty - 1), OrdType.LIMIT));
                } else {
                    engine.addOrder(order(id, side, price, qty, TimeInForce.GTC, 0, OrdType.LIMIT));
                }
                ids.add(id);
                adds++;
            }

            List<String> expected = new ArrayList<>();
            engine.visitDisplayed((o, pegged) -> expected.add(o.getSide() + " " + o.getPrice() + " ref="
                    + o.getPublicRef() + " qty=" + o.getVisibleQty()));
            assertEquals(expected, book.describe(), "queues after command " + id + " (seed " + seed + ")");

            engine.snapshotInto(l2, 1_000);
            assertLevels(l2.bidPrices, l2.bidQtys, l2.bidLevelCount, book.levels(Side.BUY), "bids", id);
            assertLevels(l2.askPrices, l2.askQtys, l2.askLevelCount, book.levels(Side.SELL), "asks", id);
        }
        assertTrue(adds > 2_000, "the flow is mostly new orders");
    }

    private static void assertLevels(long[] prices, long[] qtys, int count, List<long[]> l3, String side, long id) {
        assertEquals(count, l3.size(), side + " level count after command " + id);
        for (int i = 0; i < count; i++) {
            assertArrayEquals(new long[] {prices[i], qtys[i]}, l3.get(i), side + " level " + i + " after command " + id);
        }
    }

    /** The engine's displayed orders in queue order, as "SIDE price rREF size". */
    private List<String> displayed() {
        List<String> out = new ArrayList<>();
        engine.visitDisplayed((o, pegged) -> out.add(o.getSide() + " " + o.getPrice() + " r" + o.getPublicRef()
                + " " + o.getVisibleQty()));
        return out;
    }
}
