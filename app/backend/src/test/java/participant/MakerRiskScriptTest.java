package participant;

import event.ExecutionEventType;
import model.Prices;
import model.Side;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.ticks;
import static participant.Fixtures.view;

/**
 * The production maker of P22-2 against a scripted market (D3 test): every action it returns goes
 * through a real {@link RiskGate} and must pass, while a small in-test venue rests its orders, answers
 * every NEW and CANCEL (some a tick late) and lets an outside aggressor trade against them.
 */
class MakerRiskScriptTest {

    private static final long MAX = 8_500;

    /** The venue as far as the maker's orders go: what rests, and what is still in flight. */
    private static final class Venue {
        final long max;
        final int softPct;
        final MarketMakerStrategy maker;
        final RiskGate gate;
        final Map<Long, long[]> resting = new LinkedHashMap<>();   // id -> {side 0/1, price, remaining}
        final Deque<Action> inbox = new ArrayDeque<>();
        long last = OPEN;
        long sent;
        int sideEmptiedInsideABatch;

        /** The P22-2 production maker: 10 levels, 8,500, soft 60%, gate 6,000 / 30. */
        Venue() {
            this(MarketMakerProductionTest.production(), MAX, 60, 30);
        }

        Venue(MarketMakerStrategy.Config cfg, long max, int softPct, int maxOpenOrders) {
            this.max = max;
            this.softPct = softPct;
            this.maker = new MarketMakerStrategy(cfg, new Bots.IdSequence(Bots.Owner.MAKER));
            this.gate = new RiskGate(Bots.Owner.MAKER, cfg.risk(), cfg.maxOrderQty(), maxOpenOrders);
        }

        void exec(ExecReport e) {
            gate.onExec(e);
            maker.onExec(e);
        }

        /** One maker tick: every action through the gate, queued for the venue. */
        void tick(long now) {
            for (Action a : maker.onTick(view(Prices.NA, Prices.NA, last), now)) {
                assertNull(gate.check(a), "the gate refused " + a + " at " + now);
                inbox.add(a);
                sent++;
            }
        }

        /** The venue processes everything in flight, in order, checking the maker's own book after each step. */
        void drain() {
            boolean bidAtStart = has(Side.BUY);
            boolean askAtStart = has(Side.SELL);
            boolean belowSoft = Math.abs(gate.position()) < max * softPct / 100;
            while (!inbox.isEmpty()) {
                Action a = inbox.poll();
                if (a.kind() == Action.Kind.NEW) {
                    resting.put(a.clOrdId(), new long[] {a.side() == Side.BUY ? 0 : 1, a.priceUnits(), a.qty()});
                    exec(Fixtures.accepted(a.clOrdId(), a.side(), a.priceUnits(), a.qty()));
                } else if (resting.remove(a.origClOrdId()) != null) {
                    exec(Fixtures.cancelled(a.origClOrdId()));
                } else {
                    exec(cancelReject(a.origClOrdId()));
                }
                assertFalse(selfCrossed(), "own bid at or above own ask after " + a);
                if (belowSoft && ((bidAtStart && !has(Side.BUY)) || (askAtStart && !has(Side.SELL)))) {
                    sideEmptiedInsideABatch++;
                }
            }
        }

        /** An outsider hits the maker's best order on {@code side} for up to {@code qty}. */
        long hit(Side side, long qty) {
            Long best = null;
            for (Map.Entry<Long, long[]> e : resting.entrySet()) {
                long[] o = e.getValue();
                if (o[0] != (side == Side.BUY ? 0 : 1)) continue;
                if (best == null || (side == Side.BUY ? o[1] > resting.get(best)[1] : o[1] < resting.get(best)[1])) {
                    best = e.getKey();
                }
            }
            if (best == null) return 0;
            return fill(best, qty);
        }

        /** An outsider sweeps the maker's {@code side} best first, across levels, for up to {@code qty}. */
        long sweep(Side side, long qty) {
            long done = 0;
            while (done < qty) {
                long q = hit(side, qty - done);
                if (q == 0) break;
                done += q;
            }
            return done;
        }

        /** Levels (distinct prices) the maker rests on {@code side}. */
        int levels(Side side) {
            java.util.Set<Long> px = new java.util.HashSet<>();
            for (long[] o : resting.values()) if (o[0] == (side == Side.BUY ? 0 : 1)) px.add(o[1]);
            return px.size();
        }

        /** An outsider trades up to {@code qty} against resting order {@code id}. */
        long fill(long id, long qty) {
            long[] o = resting.get(id);
            long q = Math.min(qty, o[2]);
            o[2] -= q;
            if (o[2] == 0) resting.remove(id);
            Side agg = o[0] == 0 ? Side.SELL : Side.BUY;
            exec(Fixtures.fill(9L, id, agg, o[1], q, 0));
            last = o[1];
            return q;
        }

        boolean has(Side side) {
            for (long[] o : resting.values()) if (o[0] == (side == Side.BUY ? 0 : 1)) return true;
            return false;
        }

        boolean selfCrossed() {
            long bid = Long.MIN_VALUE;
            long ask = Long.MAX_VALUE;
            for (long[] o : resting.values()) {
                if (o[0] == 0) bid = Math.max(bid, o[1]); else ask = Math.min(ask, o[1]);
            }
            return bid >= ask;
        }

        long venueQty(Side side) {
            long q = 0;
            for (long[] o : resting.values()) if (o[0] == (side == Side.BUY ? 0 : 1)) q += o[2];
            return q;
        }

        /**
         * F3 (d): the position stays within the limit even if every order still resting on the venue
         * filled now. A cancel that loses a race to a fill is the case this guards.
         */
        void assertWithinLimitIfEverythingFills(String when) {
            long p = gate.position();
            assertTrue(Math.abs(p) <= max, "position " + p + " past the limit " + when);
            assertTrue(p + venueQty(Side.BUY) <= max,
                    "position " + p + " + resting bids " + venueQty(Side.BUY) + " past the limit " + when);
            assertTrue(-p + venueQty(Side.SELL) <= max,
                    "position " + p + " - resting asks " + venueQty(Side.SELL) + " past the limit " + when);
        }

        /** Every cancel in flight loses the race: its order fills in full before the venue reads the cancel. */
        int raceEveryCancelInFlight() {
            int raced = 0;
            for (Action a : List.copyOf(inbox)) {
                if (a.kind() == Action.Kind.CANCEL && resting.containsKey(a.origClOrdId())) {
                    fill(a.origClOrdId(), Long.MAX_VALUE);
                    raced++;
                }
            }
            return raced;
        }

        /** With nothing in flight, the maker, its gate and the venue agree: no ghost order anywhere. */
        void assertNoGhosts(String when) {
            assertTrue(inbox.isEmpty());
            assertEquals(resting.size(), gate.openOrders(), "gate open orders " + when);
            assertEquals(resting.size(), maker.ownForTest().resting().size(), "maker resting " + when);
            assertEquals(venueQty(Side.BUY), gate.workingQty(Side.BUY), "gate working bids " + when);
            assertEquals(venueQty(Side.SELL), gate.workingQty(Side.SELL), "gate working asks " + when);
            assertEquals(gate.position(), maker.ownForTest().position(), "positions " + when);
        }
    }

    /** The venue's answer to a cancel for an order it no longer has: ORDER_REJECTED naming that order. */
    private static ExecReport cancelReject(long origId) {
        return new ExecReport(ExecutionEventType.ORDER_REJECTED, origId, Prices.NA, Prices.NA, Prices.NA,
                Prices.NA, Prices.NA, Prices.NA, 0L, null);
    }

    @Test
    void theMakerNeverSendsAnOrderTheGateRefusesThroughLongShortAndBack() {
        Venue v = new Venue();
        long maxLong = 0;
        long maxShort = 0;
        long now = 1_000;
        // Sell into the bid, then buy the ask past flat to short, then sell again.
        Side[] phases = {Side.BUY, Side.SELL, Side.BUY};
        int[] lengths = {900, 1_400, 900};
        for (int p = 0; p < phases.length; p++) {
            for (int i = 0; i < lengths[p]; i++, now += 250) {
                v.tick(now);
                if (i % 3 != 2) {
                    v.drain();              // two ticks in three the venue answers at once
                }
                if (i % 2 == 0) {
                    v.hit(phases[p], 150);
                }
                if (i % 3 == 2) {
                    v.drain();              // the third, a tick late: fills land before its cancels
                }
                v.assertNoGhosts("at " + now);
                v.assertWithinLimitIfEverythingFills("at " + now);   // F3 (d)
                maxLong = Math.max(maxLong, v.gate.position());
                maxShort = Math.min(maxShort, v.gate.position());
                assertTrue(Math.abs(v.gate.position()) <= MAX, "within the hard limit at " + now);
            }
        }
        assertEquals(0, v.gate.refused(), "the gate never refused a NEW");
        assertTrue(maxLong > MAX * 60 / 100, "the script took the maker past the soft limit long: " + maxLong);
        assertTrue(maxShort < -MAX * 60 / 100, "and short: " + maxShort);
        assertEquals(0, v.sideEmptiedInsideABatch, "below the soft limit, no batch emptied a side it started with");
        assertTrue(v.sent > 0);
    }

    /** A3, F3 (c): a cancel that reaches the venue after its order fully filled leaves no ghost. */
    @Test
    void aCancelThatRacesAFullFillLeavesNoGhost() {
        Venue v = new Venue();
        v.tick(1_000);
        v.drain();
        v.last = OPEN + ticks(10);     // a print: the next requote replaces the ladder
        v.tick(2_500);
        List<Action> inFlight = new ArrayList<>(v.inbox);
        Action cancel = inFlight.stream().filter(a -> a.kind() == Action.Kind.CANCEL).findFirst().orElseThrow();
        long target = cancel.origClOrdId();
        assertTrue(v.resting.containsKey(target));

        Side side = v.maker.ownForTest().resting().stream().filter(r -> r.id == target).findFirst().orElseThrow().side;
        long countedBefore = v.gate.workingQty(side);
        long q = v.fill(target, Long.MAX_VALUE);   // the whole order fills before the cancel lands
        assertTrue(q > 0);
        assertFalse(v.maker.ownForTest().resting().stream().anyMatch(r -> r.id == target), "the fill removed it");
        assertEquals(countedBefore - q, v.gate.workingQty(side), "the filled quantity left the count with the order");
        v.drain();                                 // the venue rejects the late cancel, naming the order
        v.assertNoGhosts("after the rejected cancel");
        v.tick(4_000);
        v.drain();
        v.assertNoGhosts("after the next requote");
        assertEquals(0, v.gate.refused());
    }

    /** A3, F3 (c): a cancel that lands after a partial fill cancels the rest; the fill still counts. */
    @Test
    void aCancelThatRacesAPartialFillLeavesNoGhost() {
        Venue v = new Venue();
        v.tick(1_000);
        v.drain();
        v.last = OPEN - ticks(10);
        v.tick(2_500);
        Action cancel = v.inbox.stream().filter(a -> a.kind() == Action.Kind.CANCEL)
                .filter(a -> v.resting.get(a.origClOrdId())[2] > 100).findFirst().orElseThrow();
        long target = cancel.origClOrdId();
        long before = v.gate.position();
        Side side = v.resting.get(target)[0] == 0 ? Side.BUY : Side.SELL;
        v.fill(target, 50);
        long rest = v.resting.get(target)[2];
        assertTrue(v.maker.ownForTest().resting().stream().anyMatch(r -> r.id == target && r.cancelPending()),
                "the rest is cancel-pending");
        long counted = v.gate.workingQty(side);
        assertTrue(counted >= rest, "the pending rest still counts toward the position");
        v.drain();
        assertFalse(v.resting.containsKey(target));
        assertEquals(before + (v.gate.position() > before ? 50 : -50), v.gate.position(), "the partial fill counts");
        v.assertNoGhosts("after the cancel of the rest");
        assertEquals(0, v.gate.refused());
    }

    /**
     * F3 (a): near the limit a requote cancels an adding-side order and posts its replacement in the same
     * batch; the cancelled order fills in full before the venue reads the cancel. Counting the
     * cancel-pending order as working until the venue confirms keeps the replacement out until then, so
     * the position never passes the limit, even if every resting order filled.
     */
    @Test
    void aCancelThatLosesARaceToAFillNeverTakesTheMakerPastItsLimit() {
        Venue v = new Venue();
        long now = 1_000;
        int raced = 0;
        Side[] phases = {Side.BUY, Side.SELL, Side.BUY};
        int[] lengths = {900, 1_400, 900};
        for (int p = 0; p < phases.length; p++) {
            for (int i = 0; i < lengths[p]; i++, now += 250) {
                v.tick(now);
                raced += v.raceEveryCancelInFlight();
                v.drain();
                if (i % 2 == 0) {
                    v.hit(phases[p], 150);
                }
                v.assertWithinLimitIfEverythingFills("at " + now);
                v.assertNoGhosts("at " + now);
            }
        }
        assertTrue(raced > 0, "the script raced cancels against fills");
        assertEquals(0, v.gate.refused(), "the gate never refused a NEW");
    }

    /**
     * P22-6: the production maker at depth (45 levels of 100 / 200 / 300 then 300, limit 17,000, soft 30%,
     * skew 400 / 8, gate 6,000 / 100). Sweeps of up to 900 shares across several levels take it long past
     * the soft limit, short past it and back, with every cancel a tick late on some ticks and every cancel
     * losing its race on others. Every NEW passes the real gate, the position never passes 17,000 even if
     * everything resting filled, and the open-order cap of 2 x 45 + 2 is never the binding refusal.
     */
    @Test
    void atDepthTheMakerNeverSendsAnOrderTheGateRefuses() {
        Venue v = new Venue(MarketMakerProductionTest.deepProduction(92), 17_000, 30, 92);
        long now = 1_000;
        long maxLong = 0;
        long maxShort = 0;
        int raced = 0;
        int fullBothSides = 0;
        Side[] phases = {Side.BUY, Side.SELL, Side.BUY};
        int[] lengths = {1_200, 2_000, 1_200};
        for (int p = 0; p < phases.length; p++) {
            for (int i = 0; i < lengths[p]; i++, now += 250) {
                v.tick(now);
                if (i % 7 == 3) {
                    raced += v.raceEveryCancelInFlight();
                }
                if (i % 3 != 2) v.drain();
                if (i % 2 == 0) v.sweep(phases[p], 300 + (i % 4) * 200);
                if (i % 3 == 2) v.drain();
                v.assertNoGhosts("at " + now);
                v.assertWithinLimitIfEverythingFills("at " + now);
                assertTrue(v.gate.openOrders() <= 92, "open orders " + v.gate.openOrders());
                if (v.levels(Side.BUY) == 45 && v.levels(Side.SELL) == 45) fullBothSides++;
                maxLong = Math.max(maxLong, v.gate.position());
                maxShort = Math.min(maxShort, v.gate.position());
            }
        }
        assertEquals(0, v.gate.refused(), "the gate never refused a NEW");
        assertTrue(maxLong > 5_338, "past the last size step long: " + maxLong);
        assertTrue(maxShort < -5_338, "and short: " + maxShort);
        assertTrue(raced > 0, "the script raced cancels against fills");
        assertTrue(fullBothSides > 0, "the full 45 levels rested on both sides");
        assertEquals(0, v.sideEmptiedInsideABatch, "below the soft limit, no batch emptied a side it started with");
    }
}
