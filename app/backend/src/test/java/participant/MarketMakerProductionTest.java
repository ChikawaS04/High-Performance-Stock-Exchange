package participant;

import model.Prices;
import model.Side;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.cancels;
import static participant.Fixtures.emptyView;
import static participant.Fixtures.fill;
import static participant.Fixtures.news;
import static participant.Fixtures.side;
import static participant.Fixtures.ticks;
import static participant.Fixtures.view;

/** The maker's P16-5 settings: anchor pull, requote gap, a shorter ladder, behaviour at the limit. */
class MarketMakerProductionTest {

    /** No size skew, no gate mirror: the P16-5 behaviours alone. {@code weight} is the fair value's anchor weight. */
    private static MarketMakerStrategy.Config cfg(int levels, long maxPos, long gap, int pullMax, int weight) {
        MarketMakerStrategy.Config d = MarketMakerStrategy.Config.defaults(OPEN);
        return new MarketMakerStrategy.Config(OPEN, d.baseHalfSpreadTicks(), MarketMakerStrategy.Config.levelQtys(levels),
                d.volMultiplier(), d.requoteMoveTicks(), d.requoteIntervalMillis(), d.skewClipQty(), d.maxSkewTicks(),
                new RiskLimits(OPEN, 20, maxPos), gap, pullMax, weight, 100, 0, Long.MAX_VALUE, Integer.MAX_VALUE);
    }

    /** The production maker of P22-2: 10 levels, 8,500, gap 1 s, pull 5 at 25%, soft 60, size skew 50, skew 600 / 5, gate 6,000 / 30. */
    static MarketMakerStrategy.Config production() {
        MarketMakerStrategy.Config d = MarketMakerStrategy.Config.defaults(OPEN);
        return new MarketMakerStrategy.Config(OPEN, 2, MarketMakerStrategy.Config.levelQtys(10), d.volMultiplier(), 2,
                10_000, 600, 5, new RiskLimits(OPEN, 20, 8_500), 1_000, 5, 25, 60, 50, 6_000, 30);
    }

    /**
     * The production maker of P22-6: 45 levels (100, 200, 300, then 300; 13,200 a side), 17,000, soft 30
     * (5,100 shares, as before), size skew 50, skew 400 / 8, pull 5 at 25%, gap 1 s, gate 6,000 and the
     * given open-order cap (production 100).
     */
    static MarketMakerStrategy.Config deepProduction(int maxOpenOrders) {
        MarketMakerStrategy.Config d = MarketMakerStrategy.Config.defaults(OPEN);
        return new MarketMakerStrategy.Config(OPEN, 2, MarketMakerStrategy.Config.levelQtys(45, 300), d.volMultiplier(), 2,
                10_000, 400, 8, new RiskLimits(OPEN, 20, 17_000), 1_000, 5, 25, 30, 50, 6_000, maxOpenOrders);
    }

    static MarketMakerStrategy.Config deepProduction() {
        return deepProduction(100);
    }

    private static MarketMakerStrategy maker(MarketMakerStrategy.Config c) {
        return new MarketMakerStrategy(c, new Bots.IdSequence(Bots.Owner.MAKER));
    }

    private static MarketView lastAt(long px) {
        return view(Prices.NA, Prices.NA, px);
    }

    @Test
    void thePullIsOffByDefault() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        m.onTick(lastAt(OPEN + ticks(400)), 1_000);
        assertEquals(0, m.pullTicks());
    }

    @Test
    void thePullLeansTowardTheAnchorAndIsBounded() {
        MarketMakerStrategy m = maker(cfg(10, 8_500, 0, 5, 5));
        m.onTick(lastAt(OPEN), 1_000);
        assertEquals(0, m.pullTicks(), "no pull at the anchor");

        m.onTick(lastAt(OPEN - ticks(40)), 2_000);
        assertEquals(2, m.pullTicks(), "40 ticks below: 2 ticks up");

        m.onTick(lastAt(OPEN - ticks(19)), 3_000);
        assertEquals(0, m.pullTicks(), "5% of 19 ticks is under one tick: none");

        List<Action> out = m.onTick(lastAt(OPEN + ticks(400)), 4_000);
        assertEquals(-5, m.pullTicks(), "400 ticks above: clamped at 5 ticks down");
        long ref = OPEN + ticks(400);
        assertEquals(ref - ticks(5) - ticks(2), side(out, Side.BUY).get(0).priceUnits());
        assertEquals(ref - ticks(5) + ticks(2), side(out, Side.SELL).get(0).priceUnits());
        for (Action a : news(out)) {
            assertTrue(Prices.isOnTick(a.priceUnits()));
        }

        m.onTick(lastAt(OPEN - ticks(1_000)), 5_000);
        assertEquals(5, m.pullTicks(), "clamped the other way too");
    }

    @Test
    void theMinimumGapDefersARequoteWithoutDroppingIt() {
        MarketMakerStrategy m = maker(cfg(10, 8_500, 1_000, 0, 20));
        assertEquals(20, news(m.onTick(emptyView(), 1_000)).size());
        assertTrue(m.onTick(lastAt(OPEN + ticks(10)), 1_500).isEmpty(), "moved, but inside the gap");
        List<Action> later = m.onTick(lastAt(OPEN + ticks(10)), 2_000);
        assertEquals(20, cancels(later).size());
        assertEquals(OPEN + ticks(10) - ticks(2), side(later, Side.BUY).get(0).priceUnits());
        // F1: the cancelled ladder counts until confirmed, so the outer levels follow the confirmations,
        // at the next evaluation after the gap.
        // P22-4 release on confirmation: the posts the confirmations free go on the next tick, inside the gap.
        for (Action c : cancels(later)) m.onExec(Fixtures.cancelled(c.origClOrdId()));
        List<Action> rest = m.onTick(lastAt(OPEN + ticks(10)), 2_500);
        assertTrue(cancels(rest).isEmpty());
        assertEquals(20, news(later).size() + news(rest).size());
        assertTrue(m.onTick(lastAt(OPEN + ticks(10)), 3_000).isEmpty(), "the ladder is whole: nothing more");
    }

    @Test
    void aTenLevelLadderRestsTenASide() {
        long[] q = MarketMakerStrategy.Config.levelQtys(10);
        assertEquals(10, q.length);
        long sum = 0;
        for (long x : q) sum += x;
        assertEquals(5_500, sum);
        List<Action> out = maker(cfg(10, 8_500, 0, 0, 20)).onTick(emptyView(), 1_000);
        assertEquals(10, side(out, Side.BUY).size());
        assertEquals(10, side(out, Side.SELL).size());
    }

    @Test
    void atTheLimitOnlyTheReducingSideQuotesAndTheCentreSkews() {
        MarketMakerStrategy m = maker(cfg(10, 8_500, 0, 0, 20));
        List<Action> first = m.onTick(emptyView(), 1_000);
        long innerBid = side(first, Side.BUY).get(0).clOrdId();
        m.onExec(fill(9L, innerBid, Side.SELL, OPEN - ticks(2), 8_500, 0));
        assertEquals(8_500, m.ownForTest().position());

        List<Action> out = m.onTick(emptyView(), 20_000);
        assertTrue(side(out, Side.BUY).isEmpty(), "no bid adds to a full long");
        assertEquals(10, side(out, Side.SELL).size(), "the reducing side keeps its whole ladder");
        assertEquals(OPEN - ticks(10) + ticks(2), side(out, Side.SELL).get(0).priceUnits(), "skewed down 10 ticks");
    }

    @Test
    void aNewOpenMovesOnlyTheAnchor() {
        MarketMakerStrategy.Config c = cfg(10, 8_500, 0, 5, 5);
        MarketMakerStrategy m = maker(c);
        RiskLimits before = c.risk();
        long low = before.lowest();
        long high = before.highest();
        m.onTick(lastAt(OPEN), 1_000);
        assertEquals(0, m.pullTicks());

        m.onAnchor(OPEN + ticks(200));
        assertEquals(OPEN + ticks(200), m.anchor());
        m.onTick(lastAt(OPEN), 2_000);
        assertEquals(5, m.pullTicks(), "the new anchor pulls the centre up");
        assertSame(before, c.risk());
        assertEquals(low, c.risk().lowest(), "the band is unchanged");
        assertEquals(high, c.risk().highest());
        assertEquals(8_500, c.risk().maxPosition());

        m.onAnchor(OPEN + 1);   // off the tick: ignored
        assertEquals(OPEN + ticks(200), m.anchor());
    }

    // --- P22-2 -------------------------------------------------------------------------------

    @Test
    void theFairValueFollowsTheAnchorRefresh() {
        MarketMakerStrategy m = maker(production());
        m.onTick(lastAt(OPEN), 1_000);
        assertEquals(OPEN, m.fairValue());

        m.onAnchor(OPEN + ticks(8));
        assertEquals(OPEN + ticks(2), m.fairValue(), "25% of 8 ticks");
        List<Action> out = m.onTick(lastAt(OPEN), 3_000);   // moved 2 ticks: re-centre
        assertEquals(OPEN + ticks(2) - ticks(2), side(out, Side.BUY).get(0).priceUnits());
        assertEquals(OPEN + ticks(2) + ticks(2), side(out, Side.SELL).get(0).priceUnits());

        m.onAnchor(OPEN + ticks(400));
        assertEquals(OPEN + ticks(5), m.fairValue(), "bounded at 5 ticks");
        m.onAnchor(OPEN + 1);
        assertEquals(OPEN + ticks(400), m.anchor(), "an off-tick open is ignored");
    }

    @Test
    void aStaleRefreshWithNothingChangedSendsNothing() {
        MarketMakerStrategy m = maker(production());
        assertEquals(20, news(m.onTick(lastAt(OPEN), 1_000)).size());
        assertTrue(m.onTick(lastAt(OPEN), 11_500).isEmpty(), "past the 10 s interval, the same ladder: no message");
    }

    @Test
    void theMinimumGapStillDefersAFullRequote() {
        MarketMakerStrategy m = maker(production());
        m.onTick(lastAt(OPEN), 1_000);
        assertTrue(m.onTick(lastAt(OPEN + ticks(10)), 1_500).isEmpty(), "moved, but inside the gap");
        assertTrue(!m.onTick(lastAt(OPEN + ticks(10)), 2_000).isEmpty(), "done once the gap is over");
    }

    /** A1: a side filled away inside the gap is refilled on the next tick; nothing else is sent. */
    @Test
    void aSideFilledAwayInsideTheGapIsRefilledAtOnce() {
        MarketMakerStrategy m = maker(production());
        List<Action> first = m.onTick(lastAt(OPEN), 1_000);
        List<Long> asks = side(first, Side.SELL).stream().map(Action::clOrdId).toList();
        for (Action a : side(first, Side.BUY)) {
            m.onExec(fill(9L, a.clOrdId(), Side.SELL, a.priceUnits(), a.qty(), 0));
        }
        assertEquals(5_500, m.ownForTest().position());

        List<Action> out = m.onTick(lastAt(OPEN), 1_250);   // 250 ms into a 1 s gap
        assertTrue(cancels(out).isEmpty(), "nothing is cancelled");
        assertTrue(side(out, Side.SELL).isEmpty(), "the ask side is untouched");
        assertTrue(!side(out, Side.BUY).isEmpty(), "the bid side is refilled");
        assertEquals(OPEN - ticks(2), side(out, Side.BUY).get(0).priceUnits(), "on the ladder already on the book");
        long bids = side(out, Side.BUY).stream().mapToLong(Action::qty).sum();
        assertTrue(5_500 + bids <= 8_500, "within the limit, working counted as filled");
        assertEquals(asks, m.ownForTest().working().stream().filter(r -> r.side == Side.SELL).map(r -> r.id).toList());
        assertTrue(m.onTick(lastAt(OPEN), 1_500).isEmpty(), "and not again while the side holds quotes");
    }

    @Test
    void aSideTheLimitEmptiesSendsNothingTickAfterTick() {
        MarketMakerStrategy m = maker(production());
        List<Action> first = m.onTick(lastAt(OPEN), 1_000);
        long inner = side(first, Side.BUY).get(0).clOrdId();
        m.onExec(fill(9L, inner, Side.SELL, OPEN - ticks(2), 8_500, 0));   // at the hard limit
        m.onTick(lastAt(OPEN), 2_000);                                       // the bids go
        for (long t = 2_250; t < 2_900; t += 250) {
            assertTrue(side(m.onTick(lastAt(OPEN), t), Side.BUY).isEmpty(), "no bid at the hard limit, at " + t);
        }
    }

    @Test
    void aSizeChangeFromInventoryTriggersARequoteOfThatSideOnly() {
        MarketMakerStrategy m = maker(production());
        List<Action> first = m.onTick(lastAt(OPEN), 1_000);
        Action outer = side(first, Side.BUY).get(9);
        m.onExec(fill(9L, outer.clOrdId(), Side.SELL, outer.priceUnits(), 1_000, 0));   // long 1,000: skew 1 tick, under the move
        List<Action> out = m.onTick(lastAt(OPEN), 2_500);
        assertTrue(!out.isEmpty(), "the bid sizes shrank by a lot or more");
        assertTrue(side(out, Side.SELL).isEmpty(), "the reducing side keeps its full ladder");
        assertTrue(cancels(out).stream().allMatch(c -> first.stream()
                .anyMatch(a -> a.clOrdId() == c.origClOrdId() && a.side() == Side.BUY)), "only bids are cancelled");
    }

    /** The venue confirms every cancel in {@code out}, to the maker and its gate (F1). */
    private static void confirm(MarketMakerStrategy m, RiskGate gate, List<Action> out) {
        for (Action c : cancels(out)) {
            m.onExec(Fixtures.cancelled(c.origClOrdId()));
            gate.onExec(Fixtures.cancelled(c.origClOrdId()));
        }
    }

    /** Every action through the gate, which must pass it. */
    private static List<Action> through(RiskGate gate, List<Action> out) {
        for (Action a : out) {
            assertNull(gate.check(a), "the gate refused " + a);
        }
        return out;
    }

    private static void exec(MarketMakerStrategy m, RiskGate gate, ExecReport e) {
        m.onExec(e);
        gate.onExec(e);
    }

    // --- P22-4 release on confirmation --------------------------------------------------------

    /** Every new order in {@code out} accepted by the venue, to the maker and its gate. */
    private static void accept(MarketMakerStrategy m, RiskGate gate, List<Action> out) {
        for (Action a : news(out)) {
            exec(m, gate, Fixtures.accepted(a.clOrdId(), a.side(), a.priceUnits(), a.qty()));
        }
    }

    /**
     * A flat production maker with its ladder on the book re-centres 10 ticks up at 2,000: the 20 cancels go
     * and F1 keeps the outer levels out (5,500 a side cancel-pending against 8,500). Returns that batch.
     */
    private static List<Action> recentreUp(MarketMakerStrategy m, RiskGate gate) {
        accept(m, gate, through(gate, m.onTick(lastAt(OPEN), 1_000)));
        List<Action> moved = through(gate, m.onTick(lastAt(OPEN + ticks(10)), 2_000));
        assertEquals(20, cancels(moved).size());
        assertEquals(14, news(moved).size(), "100 to 700 a side fit beside the cancelled 5,500; the outer three wait");
        accept(m, gate, moved);
        return moved;
    }

    @Test
    void aFullRecentreAtFlatCompletesOnTheTickAfterTheConfirmations() {
        MarketMakerStrategy.Config c = production();
        MarketMakerStrategy m = maker(c);
        RiskGate gate = new RiskGate(Bots.Owner.MAKER, c.risk(), 6_000, 30);
        List<Action> moved = recentreUp(m, gate);
        assertTrue(through(gate, m.onTick(lastAt(OPEN + ticks(10)), 2_250)).isEmpty(), "nothing before a confirmation");

        confirm(m, gate, moved);
        List<Action> released = through(gate, m.onTick(lastAt(OPEN + ticks(10)), 2_500));   // inside the 1 s gap
        assertTrue(cancels(released).isEmpty(), "posts only");
        assertEquals(6, news(released).size(), "the three outer levels of each side");
        accept(m, gate, released);
        for (Side s : Side.values()) {
            List<Long> px = m.ownForTest().working().stream().filter(r -> r.side == s).map(r -> r.price).sorted().toList();
            assertEquals(10, px.size(), s + ": the whole ladder");
            long inner = side(moved, s).get(0).priceUnits();
            assertEquals(inner, s == Side.BUY ? px.get(9) : px.get(0), s + ": the inner level is the new ladder's");
        }
        assertEquals(0, gate.refused());
        assertTrue(through(gate, m.onTick(lastAt(OPEN + ticks(10)), 2_750)).isEmpty(), "whole: nothing more");
    }

    @Test
    void aCentreChangeBeforeTheReleaseSendsNothingExtra() {
        MarketMakerStrategy.Config c = production();
        MarketMakerStrategy m = maker(c);
        RiskGate gate = new RiskGate(Bots.Owner.MAKER, c.risk(), 6_000, 30);
        List<Action> moved = recentreUp(m, gate);
        confirm(m, gate, moved);

        assertTrue(through(gate, m.onTick(lastAt(OPEN + ticks(30)), 2_500)).isEmpty(),
                "the centre moved past the requote move: no release, and the gap holds the re-centre");
        List<Action> later = through(gate, m.onTick(lastAt(OPEN + ticks(30)), 3_000));
        assertTrue(!cancels(later).isEmpty(), "the normal re-centre, once the gap is over");
        assertEquals(0, gate.refused());
    }

    @Test
    void theMinimumGapStillHoldsForEveryOtherRequoteAndAReleaseDoesNotRestartIt() {
        MarketMakerStrategy.Config c = production();
        MarketMakerStrategy m = maker(c);
        RiskGate gate = new RiskGate(Bots.Owner.MAKER, c.risk(), 6_000, 30);
        List<Action> moved = recentreUp(m, gate);
        confirm(m, gate, moved);
        accept(m, gate, through(gate, m.onTick(lastAt(OPEN + ticks(10)), 2_250)));   // the release

        assertTrue(through(gate, m.onTick(lastAt(OPEN + ticks(30)), 2_500)).isEmpty(), "a re-centre inside the gap waits");
        assertTrue(through(gate, m.onTick(lastAt(OPEN + ticks(30)), 2_999)).isEmpty(), "still inside the gap");
        assertTrue(!cancels(through(gate, m.onTick(lastAt(OPEN + ticks(30)), 3_000))).isEmpty(),
                "one gap after the last evaluation, not after the release");
        assertEquals(0, gate.refused());
    }

    /** Flat ladder sizes, no size skew, no price skew, no vol widening: only the size-only change moves. */
    private static MarketMakerStrategy.Config sizeOnly(long[] levels) {
        return new MarketMakerStrategy.Config(OPEN, 2, levels, 0.0, 2, 10_000, 0, 0,
                new RiskLimits(OPEN, 20, 8_500), 1_000, 0, 0, 100, 0, 6_000, 30);
    }

    /**
     * F3 (b): near the limit a same-price size change on the adding side waits for the venue's
     * confirmation. Long 3,050 with 5,350 of bids: the level-3 bid partly filled to 150, so it is replaced
     * by 300 at the same price, and the outer 1,000 no longer fits. Both cancels go now; the 300 would make
     * 3,050 + 5,350 + 300 = 8,700 while they still count, so it waits. The other bids keep the side
     * quoted, so the sizes-changed trigger picks the post up at the first evaluation after the
     * confirmations.
     */
    @Test
    void nearTheLimitASameSizeChangeWaitsForTheConfirmationThenReposts() {
        MarketMakerStrategy.Config c = sizeOnly(MarketMakerStrategy.Config.levelQtys(10));
        MarketMakerStrategy m = maker(c);
        RiskGate gate = new RiskGate(Bots.Owner.MAKER, c.risk(), 6_000, 30);
        List<Action> first = through(gate, m.onTick(lastAt(OPEN), 1_000));
        exec(m, gate, fill(m.ownForTest().ids().next(), 9L, Side.BUY, OPEN, 2_900, 0));   // the maker lifts 2,900
        Action level3 = side(first, Side.BUY).get(2);
        exec(m, gate, fill(9L, level3.clOrdId(), Side.SELL, level3.priceUnits(), 150, 0));
        assertEquals(3_050, gate.position());

        List<Action> out = through(gate, m.onTick(lastAt(OPEN), 11_500));   // the refresh interval
        assertEquals(2, cancels(out).size(), "the partly filled level 3 and the outer level that no longer fits");
        assertTrue(news(out).isEmpty(), "the replacement waits: 3,050 + 5,350 + 300 is past 8,500");
        assertEquals(5_350, gate.workingQty(Side.BUY), "the cancelled bids still count");

        assertTrue(news(through(gate, m.onTick(lastAt(OPEN), 12_500))).isEmpty(), "and still before the confirmations");

        confirm(m, gate, out);
        List<Action> after = through(gate, m.onTick(lastAt(OPEN), 13_500));
        assertTrue(cancels(after).isEmpty());
        assertEquals(1, news(after).size());
        assertEquals(level3.priceUnits(), news(after).get(0).priceUnits(), "at the same price");
        assertEquals(300, news(after).get(0).qty());
        assertTrue(gate.position() + gate.workingQty(Side.BUY) <= 8_500);
        assertTrue(m.onTick(lastAt(OPEN), 14_500).isEmpty(), "the ladder is whole again: nothing more");
    }

    /**
     * F3 (b): the same when the replaced order was the side's only one. Long 8,400 with one bid of 100
     * partly filled to 50: its replacement would make 8,400 + 50 + 100 while the cancel counts, so the
     * bid side is empty until the confirmation; the empty-side refill (A1) posts it on the next tick
     * after the confirmation, inside the gap.
     */
    @Test
    void nearTheLimitTheEmptySideRefillPostsAfterTheConfirmation() {
        MarketMakerStrategy.Config c = sizeOnly(new long[] {100});
        MarketMakerStrategy m = maker(c);
        RiskGate gate = new RiskGate(Bots.Owner.MAKER, c.risk(), 6_000, 30);
        List<Action> first = through(gate, m.onTick(lastAt(OPEN), 1_000));
        exec(m, gate, fill(m.ownForTest().ids().next(), 9L, Side.BUY, OPEN, 8_350, 0));
        Action bid = side(first, Side.BUY).get(0);
        exec(m, gate, fill(9L, bid.clOrdId(), Side.SELL, bid.priceUnits(), 50, 0));
        assertEquals(8_400, gate.position());

        List<Action> out = through(gate, m.onTick(lastAt(OPEN), 11_500));
        assertEquals(1, cancels(out).size());
        assertTrue(news(out).isEmpty(), "8,400 + 50 + 100 is past 8,500 while the cancel counts");
        assertTrue(through(gate, m.onTick(lastAt(OPEN), 11_750)).isEmpty(), "the refill waits for the confirmation");

        confirm(m, gate, out);
        List<Action> refill = through(gate, m.onTick(lastAt(OPEN), 12_000));   // inside the 1 s gap
        assertEquals(1, news(refill).size());
        assertEquals(Side.BUY, news(refill).get(0).side());
        assertEquals(bid.priceUnits(), news(refill).get(0).priceUnits());
        assertEquals(100, news(refill).get(0).qty());
        assertTrue(gate.position() + gate.workingQty(Side.BUY) <= 8_500);
    }
}
