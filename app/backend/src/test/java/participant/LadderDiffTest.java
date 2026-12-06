package participant;

import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.ticks;

/**
 * The maker's diff requote (P22-2), pure. Every plan is applied step by step to a model of the
 * maker's resting orders and to a real {@link RiskGate}, so each test also shows that the gate
 * accepts every step and what the maker's own book looks like between steps. A cancel leaves the
 * venue's book at once but keeps counting toward the gate's position check until {@link Book#confirm}
 * feeds the venue's CANCELLED for it (P22-2 F1).
 */
class LadderDiffTest {

    private static final long[] LADDER = MarketMakerStrategy.Config.levelQtys(10);

    /** The maker's own orders as the venue holds them, and its gate. */
    private static final class Book {
        final Bots.IdSequence ids = new Bots.IdSequence(Bots.Owner.MAKER);
        final RiskLimits risk;
        final RiskGate gate;
        final LadderDiff.Limits limits;
        final Map<Long, LadderDiff.Working> resting = new LinkedHashMap<>();
        /** Cancelled on the venue, the CANCELLED not yet fed to the gate. */
        final Map<Long, LadderDiff.Working> unconfirmed = new LinkedHashMap<>();
        long position;

        Book(long maxPosition, long maxOrderQty, int maxOpenOrders) {
            risk = new RiskLimits(OPEN, 20, maxPosition);
            gate = new RiskGate(Bots.Owner.MAKER, risk, maxOrderQty, maxOpenOrders);
            limits = new LadderDiff.Limits(risk, maxOrderQty, maxOpenOrders);
        }

        long rest(Side side, long price, long qty) {
            Action a = Action.newLimit(ids.next(), side, TimeInForce.GTC, price, qty);
            assertNull(gate.check(a));
            resting.put(a.clOrdId(), new LadderDiff.Working(a.clOrdId(), side, price, qty));
            return a.clOrdId();
        }

        void restLadder(long centre, long half, long[] bidQ, long[] askQ) {
            for (int i = 0; i < bidQ.length; i++) {
                rest(Side.BUY, centre - ticks(half + i), bidQ[i]);
                rest(Side.SELL, centre + ticks(half + i), askQ[i]);
            }
        }

        /** An outsider trades {@code qty} against resting order {@code id}. */
        void fill(long id, long qty) {
            LadderDiff.Working w = resting.get(id);
            Side agg = w.side() == Side.BUY ? Side.SELL : Side.BUY;
            gate.onExec(Fixtures.fill(9L, id, agg, w.price(), qty, 0));
            position += w.side() == Side.BUY ? qty : -qty;
            if (w.remaining() <= qty) {
                resting.remove(id);
            } else {
                resting.put(id, new LadderDiff.Working(id, w.side(), w.price(), w.remaining() - qty));
            }
        }

        /** The maker buys {@code qty} as an aggressor (nothing rests). */
        void buyIoc(long qty) {
            gate.onExec(Fixtures.fill(ids.next(), 9L, Side.BUY, OPEN, qty, 0));
            position += qty;
        }

        List<LadderDiff.Working> working() {
            return new ArrayList<>(resting.values());
        }

        List<LadderDiff.Step> plan(long centre, long half, long[] bidQ, long[] askQ) {
            return result(centre, half, bidQ, askQ, null).steps();
        }

        LadderDiff.Result result(long centre, long half, long[] bidQ, long[] askQ, Side onlySide) {
            return LadderDiff.plan(working(), pending(Side.BUY), pending(Side.SELL),
                    prices(centre, half, Side.BUY, bidQ.length), bidQ,
                    prices(centre, half, Side.SELL, askQ.length), askQ, position, limits, onlySide);
        }

        long pending(Side side) {
            return unconfirmed.values().stream().filter(w -> w.side() == side).mapToLong(LadderDiff.Working::remaining).sum();
        }

        /** The venue's CANCELLED for every cancel applied so far reaches the gate. */
        void confirm() {
            for (long id : unconfirmed.keySet()) {
                gate.onExec(Fixtures.cancelled(id));
            }
            unconfirmed.clear();
        }

        /** Apply each step in order, as the venue would; the state after each one. */
        List<State> apply(List<LadderDiff.Step> steps) {
            List<State> out = new ArrayList<>();
            for (LadderDiff.Step s : steps) {
                Action a = s.isCancel() ? Action.cancel(ids.next(), s.id())
                        : Action.newLimit(ids.next(), s.side(), TimeInForce.GTC, s.price(), s.qty());
                assertNull(gate.check(a), "the gate refused " + s);
                if (s.isCancel()) {
                    LadderDiff.Working gone = resting.remove(s.id());
                    assertTrue(gone != null, "cancel of an order not resting: " + s);
                    unconfirmed.put(s.id(), gone);
                } else {
                    resting.put(a.clOrdId(), new LadderDiff.Working(a.clOrdId(), s.side(), s.price(), s.qty()));
                }
                out.add(state());
            }
            return out;
        }

        State state() {
            int bids = 0;
            int asks = 0;
            long bestBid = Long.MIN_VALUE;
            long bestAsk = Long.MAX_VALUE;
            for (LadderDiff.Working w : resting.values()) {
                if (w.side() == Side.BUY) { bids++; bestBid = Math.max(bestBid, w.price()); }
                else { asks++; bestAsk = Math.min(bestAsk, w.price()); }
            }
            return new State(bids, asks, bestBid >= bestAsk, gate.workingQty(Side.BUY), gate.workingQty(Side.SELL));
        }

        /** The resting sizes of one side, best price first. */
        List<Long> sizes(Side side) {
            return resting.values().stream().filter(w -> w.side() == side)
                    .sorted((x, y) -> side == Side.BUY ? Long.compare(y.price(), x.price()) : Long.compare(x.price(), y.price()))
                    .map(LadderDiff.Working::remaining).toList();
        }

        List<Long> pricesOf(Side side) {
            return resting.values().stream().filter(w -> w.side() == side)
                    .sorted((x, y) -> side == Side.BUY ? Long.compare(y.price(), x.price()) : Long.compare(x.price(), y.price()))
                    .map(LadderDiff.Working::price).toList();
        }
    }

    record State(int bids, int asks, boolean selfCrossed, long gateBidQty, long gateAskQty) { }

    private static long[] prices(long centre, long half, Side side, int n) {
        long[] p = new long[n];
        for (int i = 0; i < n; i++) {
            p[i] = side == Side.BUY ? centre - ticks(half + i) : centre + ticks(half + i);
        }
        return p;
    }

    private static List<Long> list(long[] a) {
        List<Long> out = new ArrayList<>();
        for (long x : a) out.add(x);
        return out;
    }

    private static List<Long> pricesList(long centre, long half, Side side, int n) {
        return list(prices(centre, half, side, n));
    }

    private static long[] plus(long[] a, long d) {
        long[] out = a.clone();
        for (int i = 0; i < out.length; i++) out[i] += d;
        return out;
    }

    private static long count(List<LadderDiff.Step> steps, boolean cancel) {
        return steps.stream().filter(s -> s.isCancel() == cancel).count();
    }

    private static void neverEmptyNeverCrossed(List<State> states) {
        for (int i = 0; i < states.size(); i++) {
            State s = states.get(i);
            assertTrue(s.bids() > 0, "bid side empty after step " + i);
            assertTrue(s.asks() > 0, "ask side empty after step " + i);
            assertFalse(s.selfCrossed(), "own bid at or above own ask after step " + i);
        }
    }

    @Test
    void anUnchangedLadderSendsNothing() {
        Book b = new Book(8_500, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        assertTrue(b.plan(OPEN, 2, LADDER, LADDER).isEmpty());
    }

    @Test
    void oneLevelAtAWrongPriceIsOneCancelAndOnePost() {
        Book b = new Book(8_500, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        // Move the fourth bid one tick past the outermost level: the ladder wants it back at its price.
        long stray = b.pricesOf(Side.BUY).get(3);
        long id = b.resting.values().stream().filter(w -> w.price() == stray).findFirst().orElseThrow().id();
        b.resting.remove(id);
        b.gate.check(Action.cancel(b.ids.next(), id));
        b.gate.onExec(Fixtures.cancelled(id));
        b.rest(Side.BUY, OPEN - ticks(12), LADDER[3]);

        List<LadderDiff.Step> steps = b.plan(OPEN, 2, LADDER, LADDER);
        assertEquals(1, count(steps, true));
        assertEquals(1, count(steps, false));
        assertEquals(OPEN - ticks(12), steps.get(0).price(), "the cancel goes first");
        assertEquals(stray, steps.get(1).price());
        neverEmptyNeverCrossed(b.apply(steps));
        assertEquals(pricesList(OPEN, 2, Side.BUY, 10), b.pricesOf(Side.BUY));
    }

    @Test
    void aSizeOnlyChangeIsACancelThenAPostAtTheSamePrice() {
        Book b = new Book(8_500, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        long[] want = LADDER.clone();
        want[2] = 500;   // 300 resting, 500 wanted
        List<LadderDiff.Step> steps = b.plan(OPEN, 2, want, LADDER);
        assertEquals(2, steps.size());
        assertTrue(steps.get(0).isCancel());
        assertEquals(OPEN - ticks(4), steps.get(0).price());
        assertFalse(steps.get(1).isCancel());
        assertEquals(OPEN - ticks(4), steps.get(1).price());
        assertEquals(500, steps.get(1).qty());
        neverEmptyNeverCrossed(b.apply(steps));
        assertEquals(list(want), b.sizes(Side.BUY));
    }

    @Test
    void aSizeWithinHalfALotIsLeftAlone() {
        Book b = new Book(8_500, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        long id = b.resting.values().stream().filter(w -> w.price() == OPEN - ticks(4)).findFirst().orElseThrow().id();
        b.fill(id, 40);   // 300 → 260: within half a lot of 300
        assertTrue(b.plan(OPEN, 2, LADDER, LADDER).isEmpty());
        b.fill(id, 10);   // 250: half a lot off, replaced
        List<LadderDiff.Step> steps = b.plan(OPEN, 2, LADDER, LADDER);
        assertEquals(2, steps.size());
        assertEquals(id, steps.get(0).id());
        assertEquals(300, steps.get(1).qty());
    }

    @Test
    void aFilledAwayLevelIsOnePostOnly() {
        Book b = new Book(8_500, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        long inner = b.resting.values().stream().filter(w -> w.price() == OPEN + ticks(2)).findFirst().orElseThrow().id();
        b.fill(inner, 100);   // short 100: the ask side reduces nothing, the bid side is the reducing side
        List<LadderDiff.Step> steps = b.plan(OPEN, 2, LADDER, LADDER);
        assertEquals(1, steps.size());
        assertEquals(LadderDiff.Step.post(Side.SELL, OPEN + ticks(2), 100), steps.get(0));
    }

    /**
     * F1: the cancelled ladder counts toward the position until the venue confirms it, so with 5,500 a
     * side against 8,500 the first batch posts the inner levels that fit beside it (3,000 of room: 100
     * to 700) and defers the outer three; after the confirmations the next requote posts them.
     */
    @Test
    void aFullShiftUpNeverEmptiesOrCrossesASide() {
        Book b = new Book(8_500, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        long up = OPEN + ticks(30);   // every new bid is above every old ask
        LadderDiff.Result first = b.result(up, 2, LADDER, LADDER, null);
        List<State> states = b.apply(first.steps());
        neverEmptyNeverCrossed(states);
        assertEquals(6, first.deferred(), "the outer three levels of each side wait for the confirmations");
        assertEquals(6, first.pendingDeferred(), "only the cancel-pending quantity keeps them out");
        assertEquals(pricesList(up, 2, Side.BUY, 7), b.pricesOf(Side.BUY));
        for (State s : states) {
            assertTrue(s.gateBidQty() <= 8_500 && s.gateAskQty() <= 8_500, "never past the limit, cancels counted");
        }
        b.confirm();
        LadderDiff.Result second = b.result(up, 2, LADDER, LADDER, null);
        assertEquals(0, second.deferred());
        assertTrue(second.steps().stream().noneMatch(LadderDiff.Step::isCancel));
        neverEmptyNeverCrossed(b.apply(second.steps()));
        assertEquals(pricesList(up, 2, Side.BUY, 10), b.pricesOf(Side.BUY));
        assertEquals(pricesList(up, 2, Side.SELL, 10), b.pricesOf(Side.SELL));
        assertEquals(list(LADDER), b.sizes(Side.BUY));
        assertEquals(list(LADDER), b.sizes(Side.SELL));
    }

    /** Release on confirmation re-plans only posts the cancel-pending quantity kept out, not the open-order cap's. */
    @Test
    void aPostTheOpenOrderCapKeepsOutIsNotPendingDeferred() {
        Book b = new Book(8_500, 6_000, 12);
        LadderDiff.Result r = b.result(OPEN, 2, LADDER, LADDER, null);
        assertEquals(12, r.steps().size());
        assertEquals(8, r.deferred(), "twelve orders under the cap of twelve");
        assertEquals(0, r.pendingDeferred(), "nothing is pending: a confirmation frees nothing");
    }

    @Test
    void aFullShiftDownNeverEmptiesOrCrossesASide() {
        Book b = new Book(8_500, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        for (long shift : new long[] {-2, -5, -13, -30}) {
            long c = OPEN + ticks(shift);
            Book fresh = new Book(8_500, 6_000, 30);
            fresh.restLadder(OPEN, 2, LADDER, LADDER);
            neverEmptyNeverCrossed(fresh.apply(fresh.plan(c, 2, LADDER, LADDER)));
            fresh.confirm();   // F1: the deferred outer levels follow the confirmations
            neverEmptyNeverCrossed(fresh.apply(fresh.plan(c, 2, LADDER, LADDER)));
            assertEquals(pricesList(c, 2, Side.BUY, 10), fresh.pricesOf(Side.BUY), "shift " + shift);
            assertEquals(pricesList(c, 2, Side.SELL, 10), fresh.pricesOf(Side.SELL), "shift " + shift);
        }
    }

    @Test
    void aKeptOrderThatNoLongerFitsTheLimitIsCancelled() {
        Book b = new Book(8_500, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        b.buyIoc(4_000);   // long 4,000 with 5,500 of bids working: 9,500 counted against 8,500
        List<LadderDiff.Step> steps = b.plan(OPEN, 2, LADDER, LADDER);
        assertEquals(1, steps.size(), "100 + ... + 900 = 4,500 still fits; the outer 1,000 does not");
        assertTrue(steps.get(0).isCancel());
        assertEquals(OPEN - ticks(11), steps.get(0).price());
        b.apply(steps);
        assertEquals(list(LADDER).subList(0, 9), b.sizes(Side.BUY));
        assertEquals(10, b.sizes(Side.SELL).size(), "the reducing side keeps every level");
    }

    @Test
    void theOpenOrderCapDefersTheBridgeAndIsNeverExceeded() {
        Book b = new Book(20_000, 6_000, 20);   // exactly the two ladders' 20 orders
        b.restLadder(OPEN, 2, LADDER, LADDER);
        long up = OPEN + ticks(30);
        List<State> states = b.apply(b.plan(up, 2, LADDER, LADDER));
        for (State s : states) {
            assertTrue(s.bids() + s.asks() <= 20, "the cap");
            assertFalse(s.selfCrossed());
        }
        assertEquals(pricesList(up, 2, Side.BUY, 10), b.pricesOf(Side.BUY));
        assertEquals(pricesList(up, 2, Side.SELL, 10), b.pricesOf(Side.SELL));
    }

    /**
     * A2 (a): every bid needs a size-only change at its own price, so the bridge rests at the price of
     * an order still working. With headroom, the gate's counted bid quantity steps 5,500 to 5,700 (the
     * bridge); the cancels free no position room until confirmed (F1), so it only rises inside the
     * batch, to 12,000, and drops to the new ladder's 6,500 on the confirmations. The bid side is never
     * empty; nothing is refused.
     */
    @Test
    void everyBidChangingSizeOnlyIsBridgedAtAWorkingOrdersPrice() {
        Book b = new Book(20_000, 6_000, 30);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        long[] want = plus(LADDER, 100);
        List<LadderDiff.Step> steps = b.plan(OPEN, 2, want, LADDER);
        assertFalse(steps.get(0).isCancel(), "the bridge goes first");
        assertEquals(OPEN - ticks(2), steps.get(0).price(), "at the inner price, where the old inner bid still rests");
        List<State> states = b.apply(steps);
        neverEmptyNeverCrossed(states);
        List<Long> gateBid = states.stream().map(State::gateBidQty).toList();
        assertEquals(5_700L, gateBid.get(0), "5,500 working plus the 200 bridge");
        assertEquals(5_700L, gateBid.get(1), "the old inner 100 cancelled, still counted until confirmed");
        for (int i = 1; i < gateBid.size(); i++) {
            assertTrue(gateBid.get(i) >= gateBid.get(i - 1), "a cancel frees no position room before its confirmation");
        }
        assertEquals(12_000L, gateBid.get(gateBid.size() - 1), "5,500 cancelled and unconfirmed + 6,500 new");
        b.confirm();
        assertEquals(6_500L, b.state().gateBidQty());
        assertEquals(list(want), b.sizes(Side.BUY));
        assertEquals(5_500L, states.get(states.size() - 1).gateAskQty(), "the ask side untouched");
    }

    /**
     * A2 (b) and F3 (b): the same near the limit. Long 2,900 with 5,500 of bids working: the 200 bridge
     * would make 8,600 against 8,500, so it waits. The cancels free no room until the venue confirms them
     * (F1), so the batch is the cancels alone and ends with the bid side empty, every post deferred. After
     * the confirmations the empty-side refill (A1) posts every level that fits.
     */
    @Test
    void nearTheLimitTheBridgeIsDeferredAndTheSideIsEmptyOnlyWithinTheBatch() {
        Book b = new Book(8_500, 6_000, 30);
        long far = b.rest(Side.BUY, OPEN - ticks(500), 2_900);
        b.fill(far, 2_900);
        b.restLadder(OPEN, 2, LADDER, LADDER);
        assertEquals(10, b.sizes(Side.BUY).size(), "2,900 + 5,500 fits");
        long[] want = plus(LADDER, 100);

        LadderDiff.Result r = b.result(OPEN, 2, want, LADDER, null);
        List<LadderDiff.Step> steps = r.steps();
        assertTrue(steps.get(0).isCancel(), "no bridge: it would breach the limit");
        assertTrue(steps.stream().allMatch(LadderDiff.Step::isCancel), "every post waits for the confirmations");
        assertEquals(9, r.deferred(), "200 + ... + 1,000 = 5,400 fits in 5,600 of room; the outer 1,100 does not");
        assertEquals(9, r.pendingDeferred(), "each of the nine waits only for the confirmations");
        List<State> states = b.apply(steps);
        assertTrue(states.stream().allMatch(s -> s.asks() > 0), "the ask side never empties");
        assertTrue(states.stream().noneMatch(State::selfCrossed));
        for (State s : states) {
            assertTrue(b.position + s.gateBidQty() <= 8_500, "never past the limit, cancels counted");
        }
        assertEquals(0, states.get(states.size() - 1).bids(), "the bid side is empty until the confirmations");

        LadderDiff.Result early = b.result(OPEN, 2, want, LADDER, Side.BUY);
        assertTrue(early.steps().isEmpty(), "a refill before the confirmations still posts nothing");

        b.confirm();
        LadderDiff.Result refill = b.result(OPEN, 2, want, LADDER, Side.BUY);
        assertEquals(0, refill.deferred());
        List<State> after = b.apply(refill.steps());
        State last = after.get(after.size() - 1);
        assertEquals(9, last.bids(), "the refill posts every level that fits");
        assertTrue(b.position + last.gateBidQty() <= 8_500);
    }

    @Test
    void theRefillOfOneSideCancelsNothingAndPostsOnlyThatSide() {
        Book b = new Book(8_500, 6_000, 30);
        for (int i = 0; i < 10; i++) b.rest(Side.SELL, OPEN + ticks(2 + i), LADDER[i]);
        List<LadderDiff.Step> steps = LadderDiff.plan(b.working(), prices(OPEN, 2, Side.BUY, 10), LADDER,
                prices(OPEN + ticks(4), 2, Side.SELL, 10), LADDER, b.position, b.limits, Side.BUY);
        assertEquals(10, steps.size());
        assertTrue(steps.stream().noneMatch(LadderDiff.Step::isCancel));
        assertTrue(steps.stream().allMatch(s -> s.side() == Side.BUY));
        b.apply(steps);
        assertEquals(pricesList(OPEN, 2, Side.BUY, 10), b.pricesOf(Side.BUY));
    }

    @Test
    void aRefillThatWouldCrossTheOtherSideIsNotPosted() {
        Book b = new Book(8_500, 6_000, 30);
        b.rest(Side.SELL, OPEN + ticks(2), 100);
        List<LadderDiff.Step> steps = LadderDiff.plan(b.working(), prices(OPEN + ticks(10), 2, Side.BUY, 3),
                new long[] {100, 200, 300}, prices(OPEN + ticks(10), 2, Side.SELL, 3), new long[] {100, 200, 300},
                0, b.limits, Side.BUY);
        assertTrue(steps.isEmpty(), "every bid would trade with the maker's own ask");
    }
}
