package participant;

import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.accepted;
import static participant.Fixtures.cancelled;
import static participant.Fixtures.fill;
import static participant.Fixtures.position;
import static participant.Fixtures.print;
import static participant.Fixtures.ticks;
import static participant.Fixtures.view;

/**
 * P22-3 (D4): each position-aware taker, started pinned at its limit in a market that keeps pushing
 * the same way, against a scripted venue. Every action goes through a real {@link RiskGate} with the
 * P22-2 F1 rule and must pass, and the bot must leave its limit instead of staying pinned.
 */
class TakerRiskScriptTest {

    /** A venue for one bot: rests its GTC orders, fills its IOCs in full, confirms its cancels. */
    private static final class Venue {
        final Strategy bot;
        final RiskGate gate;
        final Map<Long, long[]> resting = new LinkedHashMap<>();   // id -> {side 0 buy / 1 sell, price, remaining}
        final Deque<Action> inbox = new ArrayDeque<>();
        long bought;
        long sold;

        Venue(Strategy bot, RiskLimits risk) {
            this.bot = bot;
            this.gate = new RiskGate(bot.owner(), risk, 6_000, 30);
        }

        void exec(ExecReport e) {
            gate.onExec(e);
            bot.onExec(e);
        }

        void tick(MarketView v, long now) {
            for (Action a : bot.onTick(v, now)) {
                assertNull(gate.check(a), "the gate refused " + a + " at " + now);
                inbox.add(a);
            }
        }

        void drain() {
            while (!inbox.isEmpty()) {
                Action a = inbox.poll();
                if (a.kind() == Action.Kind.CANCEL) {
                    if (resting.remove(a.origClOrdId()) != null) exec(cancelled(a.origClOrdId()));
                } else if (a.tif() == TimeInForce.IOC) {
                    count(a.side(), a.qty());
                    exec(fill(a.clOrdId(), 9L, a.side(), a.priceUnits(), a.qty(), 0));
                } else {
                    resting.put(a.clOrdId(), new long[] {a.side() == Side.BUY ? 0 : 1, a.priceUnits(), a.qty()});
                    exec(accepted(a.clOrdId(), a.side(), a.priceUnits(), a.qty()));
                }
            }
        }

        /** Outside aggressors trade up to {@code perOrder} against each resting order of the bot. */
        void outsideTakes(long perOrder) {
            for (Iterator<Map.Entry<Long, long[]>> it = resting.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Long, long[]> e = it.next();
                long[] o = e.getValue();
                long q = Math.min(perOrder, o[2]);
                Side side = o[0] == 0 ? Side.BUY : Side.SELL;
                o[2] -= q;
                if (o[2] == 0) it.remove();
                count(side, q);
                exec(fill(9L, e.getKey(), OwnOrders.opposite(side), o[1], q, 0));
            }
        }

        void count(Side side, long q) {
            if (side == Side.BUY) bought += q; else sold += q;
        }
    }

    @Test
    void trendPinnedInAPersistentUpRegimeTradesBackOutAndSettlesBelowItsLimit() {
        TrendFollowerStrategy.Config d = TrendFollowerStrategy.Config.defaults(OPEN);
        RiskLimits risk = new RiskLimits(OPEN, 20, 1_500);
        TrendFollowerStrategy t = new TrendFollowerStrategy(new TrendFollowerStrategy.Config(OPEN, d.fastHalfLife(),
                d.slowHalfLife(), d.signalTicks(), d.warmupTrades(), 50, d.throughTicks(), 3_000, 6_000, risk, 50),
                new Bots.IdSequence(Bots.Owner.TREND), new SplittableRandom(1));
        Venue v = new Venue(t, risk);
        v.exec(position(Bots.Owner.TREND, 1_500, OPEN));

        int steps = 1_000;
        int pinned = 0;
        long sum = 0;
        int leftAt = -1;
        for (int i = 0; i < steps; i++) {
            long last = OPEN + ticks(i);                     // a market that only rises, one tick a trade
            t.onExec(print(last));
            v.tick(view(last - ticks(1), last + ticks(1), last), i * 6_000L);
            v.drain();
            long pos = t.ownForTest().position();
            if (i >= 20) assertEquals(TrendFollowerStrategy.Regime.UP, t.regime(), "the regime never turns");
            if (pos > 1_500 - 50) pinned++;
            if (pos <= 1_500 - 50 && leftAt < 0) leftAt = i;
            sum += pos;
            assertTrue(Math.abs(pos) <= 1_500);
        }
        assertTrue(leftAt >= 0 && leftAt <= 25, "left the pinned zone at step " + leftAt);
        assertTrue(pinned * 10 <= steps, "pinned " + pinned + " of " + steps);
        long mean = sum / steps;
        assertTrue(mean > 900 && mean < 1_350, "settles near three quarters of the limit: " + mean);
        assertTrue(v.bought > 0 && v.sold > 0, "trades both ways");
        assertEquals(0, v.gate.refused());
    }

    @Test
    void instPinnedShortStartsBuyingAndNeverReturnsToItsLimit() {
        InstitutionalStrategy s = InstitutionalStrategyTest.production(3);
        Venue v = new Venue(s, new RiskLimits(OPEN, 20, 10_000));
        v.exec(position(Bots.Owner.INST, -9_900, OPEN));
        MarketView book = view(OPEN - ticks(1), OPEN + ticks(1), OPEN);

        long worst = 0;
        long highest = Long.MIN_VALUE;
        for (int i = 0; i < 4 * 3_600; i++) {                 // four hours, one tick a second
            long now = i * 1_000L;
            v.tick(book, now);
            v.drain();
            if (i % 3 == 0) v.outsideTakes(200);
            long pos = s.ownForTest().position();
            if (i > 3_600) worst = Math.max(worst, Math.abs(pos));
            highest = Math.max(highest, pos);
            assertTrue(Math.abs(pos) <= 9_900, "never past where it started: " + pos);
        }
        assertTrue(highest > -9_000, "left the limit: highest " + highest);
        assertTrue(worst <= 10_000 - 200, "never pinned again after the first hour: " + worst);
        assertEquals(0, v.gate.refused());
    }

    @Test
    void revertHeldAtItsHoldLevelTimeStopsOutAndCycles() {
        MeanReversionStrategy.Config c = MeanReversionStrategy.Config.defaults(OPEN);
        MeanReversionStrategy m = new MeanReversionStrategy(c, new Bots.IdSequence(Bots.Owner.REVERT));
        Venue v = new Venue(m, c.risk());
        v.exec(position(Bots.Owner.REVERT, 1_600, OPEN));
        long last = OPEN - ticks(30);                         // the market stays far below the open
        MarketView book = view(last - ticks(1), last + ticks(1), last);

        int steps = 3_600;
        int atHold = 0;
        long lowest = Long.MAX_VALUE;
        int exits = 0;
        boolean wasExiting = false;
        for (int i = 0; i < steps; i++) {
            m.onExec(print(last));
            v.tick(book, i * 1_000L);
            v.drain();
            v.outsideTakes(100);
            long pos = m.ownForTest().position();
            if (RevertSignal.atHold(pos, m.holdLevel())) atHold++;
            if (i > 200) lowest = Math.min(lowest, pos);
            if (m.exiting() && !wasExiting) exits++;
            wasExiting = m.exiting();
            assertTrue(pos <= 2_000 - 100, "never pinned: " + pos);
            assertTrue(pos >= 0, "a buyer fading a fall never goes short: " + pos);
        }
        assertTrue(exits >= 5, "the time stop cycles: " + exits);
        assertTrue(lowest <= 1_000, "exits to half the limit: " + lowest);
        assertTrue(atHold < steps, "not stuck at the hold all run: " + atHold);
        assertTrue(v.sold > 0 && v.bought > 0);
        assertEquals(0, v.gate.refused());
    }
}
