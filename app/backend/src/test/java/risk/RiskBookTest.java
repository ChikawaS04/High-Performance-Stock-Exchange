package risk;

import com.lmax.disruptor.RingBuffer;
import engine.MatchingEngine;
import engine.MatchingEngineHandler;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.ExecutionEventType;
import event.OrderEvent;
import event.OrderEventType;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static risk.RiskOrders.*;

/**
 * Reservations against the real engine, on one thread: {@link #send} checks and forwards as the stage does, and the
 * engine's events reach the book only at {@link #settle}, so how long an order is in flight is the test's choice.
 */
class RiskBookTest {

    private static final int DAY = 20261102;

    private final MatchingEngine engine = new MatchingEngine();
    private final RingBuffer<ExecutionEvent> outbound =
            RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1 << 16);
    private final MatchingEngineHandler handler = new MatchingEngineHandler(engine, outbound);
    private final List<RiskNotice> notices = new ArrayList<>();
    private long marketOpen = -1L;
    private final RiskBook book = new RiskBook(() -> marketOpen, notices::add);

    private final List<OrderEvent> queued = new ArrayList<>();
    private long seq;
    private long applied;
    private long read = -1L;
    private long houseIds = 100L;

    @BeforeEach
    void open() {
        engine.setExecutionListener(handler);
        passes(session(OrderEventType.SESSION_OPEN, DAY));
        settle();
        book.apply(new RiskUpdate.LastClose(PX));
    }

    private Exposure fund(long cash, long position) {
        return fund(FIRM, cash, position);
    }

    private Exposure fund(long participant, long cash, long position) {
        book.apply(new RiskUpdate.Open(participant, true, wide(), cash, position));
        return book.exposure(participant);
    }

    /** The stage's step for one command; the engine has not seen it yet. */
    private RiskReason send(OrderEvent e) {
        if (e.eventType == OrderEventType.NEW_ORDER && e.participantId != HOUSE) {
            RiskReason refusal = book.check(e);
            if (refusal != null) return refusal;
            book.reserve(e, seq + 1L);
        }
        seq++;
        queued.add(e);
        return null;
    }

    private void passes(OrderEvent e) {
        assertNull(send(e));
    }

    /** The engine takes everything queued and the book sees every event. */
    private void settle() {
        for (OrderEvent e : queued) handler.onCommand(e, ++applied);
        queued.clear();
        while (read < outbound.getCursor()) book.onEvent(outbound.get(++read));
    }

    private void house(Side side, long price, long quantity) {
        passes(order(HOUSE, houseIds++, side, price, quantity, TimeInForce.GTC));
    }

    private static void assertHolds(Exposure x, long cash, long reserved, long position, long buys, long sells,
                                    int open) {
        assertEquals(List.of(cash, reserved, position, buys, sells, (long) open), List.of(x.cash, x.reservedCash,
                x.position, x.openBuyQuantity, x.openSellQuantity, (long) x.openOrders),
                "cash, reserved, position, open buys, open sells, open orders");
        assertFalse(x.broken);
    }

    @Test
    void theSecondOfTwoQuickBuysSeesTheFirst() {
        Exposure x = fund(15L * PX, 0L);
        passes(limit(1L, Side.BUY, PX, 10L));
        assertEquals(RiskReason.BUYING_POWER, send(limit(2L, Side.BUY, PX, 10L)), "the engine has seen neither");
        assertHolds(x, 15L * PX, 10L * PX, 0L, 10L, 0L, 1);
        settle();
        assertHolds(x, 15L * PX, 10L * PX, 0L, 10L, 0L, 1);
        assertEquals(1, book.restingOrders());
        passes(limit(3L, Side.BUY, PX, 5L));
    }

    @Test
    void theSameSharesCannotBeOfferedTwice() {
        Exposure x = fund(0L, 10L);
        passes(limit(1L, Side.SELL, PX, 10L));
        assertEquals(RiskReason.INSUFFICIENT_POSITION, send(limit(2L, Side.SELL, PX, 1L)));
        settle();
        assertEquals(RiskReason.INSUFFICIENT_POSITION, send(limit(3L, Side.SELL, PX, 1L)));
        passes(cancel(FIRM, 4L, 1L));
        settle();
        assertHolds(x, 0L, 0L, 10L, 0L, 0L, 0);
        passes(limit(5L, Side.SELL, PX, 10L));
    }

    @Test
    void partialFillsAndPriceImprovement() {
        Exposure x = fund(10L * PX, 0L);
        house(Side.SELL, PX - 10_000L, 4L);
        passes(limit(1L, Side.BUY, PX, 10L));
        settle();
        long paid = 4L * (PX - 10_000L);
        assertHolds(x, 10L * PX - paid, 6L * PX, 4L, 6L, 0L, 1);
        assertEquals(40_000L, x.buyingPower(), "the improvement is back at once");
        house(Side.SELL, PX, 1L);   // our order is passive now
        settle();
        assertHolds(x, 10L * PX - paid - PX, 5L * PX, 5L, 5L, 0L, 1);
        passes(cancel(FIRM, 2L, 1L));
        settle();
        assertHolds(x, 10L * PX - paid - PX, 0L, 5L, 0L, 0L, 0);
    }

    @Test
    void iocAndFokRemaindersAreReleased() {
        Exposure x = fund(10L * PX, 0L);
        house(Side.SELL, PX, 4L);
        passes(order(FIRM, 1L, Side.BUY, PX, 10L, TimeInForce.IOC));
        assertHolds(x, 10L * PX, 10L * PX, 0L, 10L, 0L, 0);
        settle();
        assertHolds(x, 6L * PX, 0L, 4L, 0L, 0L, 0);
        passes(order(FIRM, 2L, Side.BUY, PX, 6L, TimeInForce.FOK));
        settle();
        assertHolds(x, 6L * PX, 0L, 4L, 0L, 0L, 0);
        assertTrue(book.nothingInFlight());
    }

    /** Orders the engine rejects after the stage passed them. */
    @Test
    void anEngineRejectReleasesExactlyItsOwnReservation() {
        Exposure x = fund(100L * PX, 0L);
        passes(limit(1L, Side.BUY, PX, 10L));
        OrderEvent iceberg = order(FIRM, 2L, Side.BUY, PX, 20L, TimeInForce.IOC);
        iceberg.maxFloor = 5L;
        passes(iceberg);
        passes(limit(1L, Side.BUY, PX, 30L));        // the id of an order on its way to the book
        passes(limit(3L, Side.BUY, PX + 1L, 1L));    // off the tick
        assertEquals(60L * PX + PX + 1L, x.reservedCash);
        settle();
        assertHolds(x, 100L * PX, 10L * PX, 0L, 10L, 0L, 1);
        passes(session(OrderEventType.SESSION_CLOSE, DAY));
        passes(limit(4L, Side.BUY, PX, 5L));
        settle();
        assertHolds(x, 100L * PX, 10L * PX, 0L, 10L, 0L, 1);
    }

    @Test
    void aFailedCancelReleasesNothing() {
        Exposure x = fund(100L * PX, 10L);
        Exposure other = fund(FIRM + 1L, 100L * PX, 0L);
        passes(limit(1L, Side.BUY, PX, 10L));
        passes(cancel(FIRM + 1L, 5L, 1L));   // someone else's order
        passes(limit(2L, Side.BUY, PX, 1L));
        passes(cancel(FIRM, 6L, 99L));
        settle();
        assertHolds(x, 100L * PX, 11L * PX, 10L, 11L, 0L, 2);
        assertHolds(other, 100L * PX, 0L, 0L, 0L, 0L, 0);
    }

    @Test
    void anIcebergHoldsItsFullQuantityThroughItsRefreshes() {
        Exposure x = fund(0L, 10L);
        OrderEvent iceberg = limit(1L, Side.SELL, PX, 10L);
        iceberg.maxFloor = 2L;
        passes(iceberg);
        settle();
        assertHolds(x, 0L, 0L, 10L, 0L, 10L, 1);
        house(Side.BUY, PX, 5L);
        settle();
        assertHolds(x, 5L * PX, 0L, 5L, 0L, 5L, 1);
        house(Side.BUY, PX, 5L);
        settle();
        assertHolds(x, 10L * PX, 0L, 0L, 0L, 0L, 0);
        assertEquals(0, book.restingOrders());
    }

    /** A lit order that makes a midpoint sets two resting pegs against each other: neither is the command's order. */
    @Test
    void aPegPoolCrossSettlesBothRestingPegs() {
        Exposure buyer = fund(100L * PX, 0L);
        Exposure seller = fund(FIRM + 1L, 100L * PX, 10L);
        passes(peg(FIRM, 1L, Side.BUY, 10L, TimeInForce.GTC));
        passes(peg(FIRM + 1L, 1L, Side.SELL, 6L, TimeInForce.GTC));
        house(Side.BUY, PX - 100L, 1L);
        settle();
        assertHolds(buyer, 100L * PX, 20L * PX, 0L, 10L, 0L, 1);   // the 100% collar's upper bound is 2 x PX
        passes(order(FIRM + 1L, 3L, Side.SELL, PX + 100L, 4L, TimeInForce.GTC));
        settle();
        assertHolds(buyer, 94L * PX, 8L * PX, 6L, 4L, 0L, 1);
        assertHolds(seller, 106L * PX, 0L, 4L, 0L, 4L, 1);
    }

    @Test
    void twoExternalFirmsTradingAreBothCharged() {
        Exposure a = fund(10L * PX, 0L);
        Exposure b = fund(FIRM + 1L, 0L, 10L);
        passes(limit(1L, Side.BUY, PX, 10L));
        passes(order(FIRM + 1L, 1L, Side.SELL, PX, 10L, TimeInForce.IOC));
        settle();
        assertHolds(a, 0L, 0L, 10L, 0L, 0L, 0);
        assertHolds(b, 10L * PX, 0L, 0L, 0L, 0L, 0);
    }

    @Test
    void aSelfTradeNets() {
        Exposure x = fund(10L * PX, 10L);
        passes(limit(1L, Side.BUY, PX, 10L));
        passes(limit(2L, Side.SELL, PX, 10L));
        settle();
        assertHolds(x, 10L * PX, 0L, 10L, 0L, 0L, 0);
    }

    /**
     * Amendment d: a peg reserved at the collar's upper bound fills above it once the market has moved. Buying power
     * goes negative, new buys are refused, nothing throws, and sells and a deposit bring it back.
     */
    @Test
    void aPegThatFillsAboveItsReservationDrivesBuyingPowerNegative() {
        book.apply(new RiskUpdate.Open(FIRM, true, limits(1_000L, 1_000_000_000_000L, 100, 100, -1L), 10_100_000L, 0L));
        Exposure x = book.exposure(FIRM);
        house(Side.BUY, PX - 100L, 1L);
        house(Side.SELL, PX + 100L, 1L);
        settle();
        passes(peg(FIRM, 1L, Side.BUY, 10L, TimeInForce.GTC));
        settle();
        assertEquals(0L, x.buyingPower(), "everything is held at $101");

        // The market moves to $200 before anybody sells at the midpoint.
        house(Side.BUY, PX + 100L, 1L);
        house(Side.SELL, 2L * PX + 100L, 5L);
        house(Side.BUY, 2L * PX - 100L, 5L);
        passes(peg(HOUSE, houseIds++, Side.SELL, 10L, TimeInForce.GTC));
        settle();
        assertHolds(x, 10_100_000L - 20L * PX, 0L, 10L, 0L, 0L, 0);
        assertTrue(x.buyingPower() < 0L);
        assertEquals(RiskReason.BUYING_POWER, send(limit(2L, Side.BUY, 2L * PX, 1L)));

        passes(order(FIRM, 3L, Side.SELL, 2L * PX - 100L, 4L, TimeInForce.IOC));   // sells go on
        settle();
        assertEquals(10_100_000L - 20L * PX + 4L * (2L * PX - 100L), x.cash);
        assertEquals(RiskReason.BUYING_POWER, send(limit(4L, Side.BUY, 2L * PX, 1L)));
        book.apply(new RiskUpdate.Ledger(FIRM, DAY, 5L * PX, 0L));
        passes(limit(5L, Side.BUY, 2L * PX, 1L));
        assertTrue(notices.isEmpty());
    }

    private static ExecutionEvent trade(long passive, long price, long quantity) {
        ExecutionEvent e = new ExecutionEvent();
        e.eventType = ExecutionEventType.ORDER_FILLED;
        e.aggressorSide = Side.BUY;
        e.aggressorParticipantId = HOUSE;
        e.passiveParticipantId = passive;
        e.passiveOrderId = 9L;
        e.price = price;
        e.filledQuantity = quantity;
        return e;
    }

    /** Amendment g. */
    @Test
    void theReferenceIsTheLastTradeThenTheCandleThenTheMarketOpenThenNothing() {
        RiskBook fresh = new RiskBook(() -> marketOpen, notices::add);
        fresh.apply(new RiskUpdate.Open(FIRM, true, wide(), 1_000L * PX, 0L));
        assertEquals(RiskReason.NO_REFERENCE_PRICE, fresh.check(limit(1L, Side.BUY, PX, 1L)));
        assertEquals(RiskReason.NO_REFERENCE_PRICE, fresh.check(peg(FIRM, 1L, Side.BUY, 1L, TimeInForce.GTC)));
        marketOpen = 3_000_000L;
        assertEquals(3_000_000L, fresh.reference());
        assertNull(fresh.check(limit(1L, Side.BUY, PX, 1L)));
        assertNull(fresh.check(peg(FIRM, 1L, Side.BUY, 1L, TimeInForce.GTC)));
        fresh.apply(new RiskUpdate.LastClose(2_000_000L));
        assertEquals(2_000_000L, fresh.reference());
        fresh.onEvent(trade(HOUSE, 1_500_000L, 1L));
        assertEquals(1_500_000L, fresh.reference());
        ExecutionEvent close = new ExecutionEvent();
        close.eventType = ExecutionEventType.SESSION_CLOSED;
        close.businessDate = DAY;
        fresh.onEvent(close);
        assertEquals(1_500_000L, fresh.reference(), "carried over midnight");
    }

    @Test
    void anAmountOutOfRangeBreaksTheAccountAndNotTheVenue() {
        Exposure x = fund(0L, 10L);
        book.onEvent(trade(FIRM, Long.MAX_VALUE, 2L));
        assertTrue(x.broken);
        assertEquals(List.of(new RiskNotice.Broken(FIRM)), notices);
        assertEquals(RiskReason.RISK_UNAVAILABLE, send(limit(1L, Side.SELL, PX, 1L)));
        assertEquals(PX, book.reference(), "such a price is no reference");
    }

    /** Amendment c, on the stage's side: compared with the close, never loaded over the running values. */
    @Test
    void clearingIsComparedWithTheCloseAndNeverLoaded() {
        Exposure x = fund(100L * PX, 10L);
        house(Side.BUY, PX, 4L);
        passes(limit(1L, Side.SELL, PX, 4L));
        passes(session(OrderEventType.SESSION_CLOSE, DAY));
        passes(session(OrderEventType.SESSION_OPEN, DAY + 1));
        house(Side.SELL, PX, 2L);
        passes(limit(2L, Side.BUY, PX, 2L));
        settle();
        book.apply(new RiskUpdate.Ledger(FIRM, DAY, 7L, 0L));       // dated the closed day, read after its close
        book.apply(new RiskUpdate.Ledger(FIRM, DAY + 1, 11L, 1L));  // and the new day
        book.apply(new RiskUpdate.Cleared(FIRM, DAY, 104L * PX + 7L, 6L));
        assertTrue(notices.isEmpty());
        assertHolds(x, 102L * PX + 18L, 0L, 9L, 0L, 0L, 0);
        book.apply(new RiskUpdate.Cleared(FIRM, DAY, 104L * PX, 6L));
        assertEquals(List.of(new RiskNotice.Mismatch(FIRM, DAY, 104L * PX + 7L, 104L * PX, 6L, 6L)), notices);
        assertHolds(x, 102L * PX + 18L, 0L, 9L, 0L, 0L, 0);
        book.apply(new RiskUpdate.Cleared(FIRM, DAY - 1, 0L, 0L));
        assertEquals(1, notices.size(), "a close this process did not see is not compared");
        book.apply(new RiskUpdate.Open(FIRM, true, wide(), 1L, 1L));
        assertHolds(x, 102L * PX + 18L, 0L, 9L, 0L, 0L, 0);
    }

    /**
     * Random orders of every kind from two firms and the house, with the events arriving in lumps. At every settle
     * the reservations are exactly the engine's open orders and the wallets exactly the fills.
     */
    @ParameterizedTest
    @ValueSource(longs = {1L, 2L, 3L, 4L, 5L, 6L})
    void reservationsEqualTheEnginesOpenOrders(long seed) {
        Random random = new Random(seed);
        long[] firms = {FIRM, FIRM + 1L};
        Map<Long, long[]> wallets = new HashMap<>();
        for (long firm : firms) {
            fund(firm, 100L * PX, 100L);
            wallets.put(firm, new long[]{100L * PX, 100L});
        }
        int refused = 0;
        for (int i = 0; i < 20_000; i++) {
            long who = random.nextInt(3) == 0 ? HOUSE : firms[random.nextInt(2)];
            long id = 1L + random.nextInt(60);
            Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
            long quantity = 1L + random.nextInt(20);
            TimeInForce tif = TimeInForce.values()[random.nextInt(3)];
            OrderEvent e = switch (random.nextInt(8)) {
                case 0, 1 -> cancel(who, 1_000L + i, id);
                case 2 -> peg(who, id, side, quantity, tif);
                case 3 -> {
                    OrderEvent iceberg = order(who, id, side, price(random), quantity, tif);
                    iceberg.maxFloor = 1L + random.nextInt((int) quantity);
                    yield iceberg;
                }
                default -> order(who, id, side, price(random), quantity, tif);
            };
            if (send(e) != null) refused++;
            if (random.nextInt(5) != 0) continue;
            long from = read;
            settle();
            for (long s = from + 1L; s <= read; s++) count(outbound.get(s), wallets);
            for (long firm : firms) {
                Exposure x = book.exposure(firm);
                assertArrayEquals(wallets.get(firm), new long[]{x.cash, x.position}, "wallet of " + firm + " at " + i);
                assertReservationsMatchTheBook(x);
            }
            assertTrue(book.nothingInFlight());
        }
        assertTrue(refused > 100, "refused " + refused);
        assertTrue(notices.isEmpty());
    }

    private static long price(Random random) {
        return PX + 100L * (random.nextInt(21) - 10);
    }

    private static void count(ExecutionEvent e, Map<Long, long[]> wallets) {
        if (e.filledQuantity <= 0L) return;
        long value = e.price * e.filledQuantity;
        boolean aggressorBuys = e.aggressorSide == Side.BUY;
        move(wallets.get(e.aggressorParticipantId), aggressorBuys, value, e.filledQuantity);
        move(wallets.get(e.passiveParticipantId), !aggressorBuys, value, e.filledQuantity);
    }

    private static void move(long[] wallet, boolean buys, long value, long quantity) {
        if (wallet == null) return;
        wallet[0] += buys ? -value : value;
        wallet[1] += buys ? quantity : -quantity;
    }

    private void assertReservationsMatchTheBook(Exposure x) {
        long[] held = new long[4];   // buys, sells, orders, cash of the limit buys
        boolean[] pegBuy = new boolean[1];
        engine.visitResting((o, pegged) -> {
            if (o.getParticipantID() != x.participantId) return;
            held[2]++;
            if (o.getSide() == Side.BUY) {
                held[0] += o.getQuantity();
                if (!pegged) {
                    held[3] += o.getPrice() * o.getQuantity();
                } else {
                    pegBuy[0] = true;
                }
            } else {
                held[1] += o.getQuantity();
            }
        });
        assertEquals(List.of(held[0], held[1], held[2]),
                List.of(x.openBuyQuantity, x.openSellQuantity, (long) x.openOrders));
        if (pegBuy[0]) {
            assertTrue(x.reservedCash > held[3]);
        } else {
            assertEquals(held[3], x.reservedCash);
        }
        assertTrue(x.position >= x.openSellQuantity, "shares offered beyond those held");
    }
}
