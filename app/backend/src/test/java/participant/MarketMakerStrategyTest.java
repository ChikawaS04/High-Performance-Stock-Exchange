package participant;

import model.Prices;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.accepted;
import static participant.Fixtures.cancels;
import static participant.Fixtures.emptyView;
import static participant.Fixtures.fill;
import static participant.Fixtures.news;
import static participant.Fixtures.print;
import static participant.Fixtures.side;
import static participant.Fixtures.ticks;
import static participant.Fixtures.view;

class MarketMakerStrategyTest {

    private static MarketMakerStrategy maker(MarketMakerStrategy.Config cfg) {
        return new MarketMakerStrategy(cfg, new Bots.IdSequence(Bots.Owner.MAKER));
    }

    /** The ladder resting after a requote (sent NEWs count, cancelled orders do not), best price first. */
    private static List<OwnOrders.Resting> working(MarketMakerStrategy m, Side side) {
        return m.ownForTest().working().stream().filter(r -> r.side == side)
                .sorted((x, y) -> side == Side.BUY ? Long.compare(y.price, x.price) : Long.compare(x.price, y.price))
                .toList();
    }

    /** The venue confirms every cancel in {@code out} (P22-2 F1: until then the cancelled quantity still counts). */
    private static void confirm(MarketMakerStrategy m, List<Action> out) {
        for (Action c : cancels(out)) {
            m.onExec(Fixtures.cancelled(c.origClOrdId()));
        }
    }

    private static MarketMakerStrategy.Config cfg(RiskLimits risk, long skewClip) {
        MarketMakerStrategy.Config d = MarketMakerStrategy.Config.defaults(OPEN);
        return new MarketMakerStrategy.Config(OPEN, d.baseHalfSpreadTicks(), d.levelQtys(), d.volMultiplier(),
                d.requoteMoveTicks(), d.requoteIntervalMillis(), skewClip, d.maxSkewTicks(), risk);
    }

    /** The default ladder, inner first: 100 .. 1000 over ten levels, then 1000 for ten more. */
    private static final List<Long> LADDER = List.of(100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L, 900L, 1_000L,
            1_000L, 1_000L, 1_000L, 1_000L, 1_000L, 1_000L, 1_000L, 1_000L, 1_000L, 1_000L);

    @Test
    void theFirstTickLaddersTwentyLevelsEachSideOfTheOpen() {
        MarketMakerStrategy.Config cfg = MarketMakerStrategy.Config.defaults(OPEN);
        MarketMakerStrategy m = maker(cfg);
        List<Action> out = m.onTick(emptyView(), 1_000);

        List<Long> bids = new ArrayList<>();
        List<Long> asks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            bids.add(OPEN - ticks(2 + i));
            asks.add(OPEN + ticks(2 + i));
        }
        assertEquals(bids, side(out, Side.BUY).stream().map(Action::priceUnits).toList());
        assertEquals(asks, side(out, Side.SELL).stream().map(Action::priceUnits).toList());
        assertEquals(LADDER, side(out, Side.BUY).stream().map(Action::qty).toList());
        assertEquals(LADDER, side(out, Side.SELL).stream().map(Action::qty).toList());
        for (Action a : out) {
            assertEquals(TimeInForce.GTC, a.tif());
            assertTrue(Prices.isOnTick(a.priceUnits()));
            assertTrue(cfg.risk().inBand(a.priceUnits()), "inside the band: " + a.priceUnits());
            assertEquals(Bots.Owner.MAKER, Bots.owner(a.clOrdId()));
        }
    }

    @Test
    void theDefaultLadderFitsAnyBookDepthAndItsLimitCoversAWholeSide() {
        MarketMakerStrategy.Config cfg = MarketMakerStrategy.Config.defaults(OPEN);
        assertEquals(MarketMakerStrategy.Config.DEFAULT_LEVELS, cfg.levelQtys().length);
        // P22-5: the venue's depth is configurable; the default ladder fits the smallest valid cap.
        // P22-6's deeper ladder replaces this on purpose (bots are external participants, D10).
        assertTrue(MarketMakerStrategy.Config.DEFAULT_LEVELS <= event.BookSnapshotEvent.MIN_DEPTH_LEVELS);
        long side = LADDER.stream().mapToLong(Long::longValue).sum();
        assertEquals(15_500, side);
        assertEquals(side + 3_000, cfg.risk().maxPosition());
    }

    @Test
    void theFullLadderStillRestsOnBothSidesAtThreeThousandLong() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        List<Action> first = m.onTick(emptyView(), 1_000);
        long innerBid = side(first, Side.BUY).get(0).clOrdId();
        m.onExec(fill(9L, innerBid, Side.SELL, OPEN - ticks(2), 3_000, 0));
        assertEquals(3_000, m.ownForTest().position());

        confirm(m, m.onTick(emptyView(), 20_000));
        m.onTick(emptyView(), 20_250);   // F1: the levels that waited for the confirmations
        assertEquals(20, working(m, Side.BUY).size(), "3,000 + 15,500 is exactly the limit");
        assertEquals(20, working(m, Side.SELL).size());
    }

    @Test
    void pastTheInventoryRangeOnlyTheOuterLevelsOnTheAddingSideDrop() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        List<Action> first = m.onTick(emptyView(), 1_000);
        long innerBid = side(first, Side.BUY).get(0).clOrdId();
        m.onExec(fill(9L, innerBid, Side.SELL, OPEN - ticks(2), 4_500, 0));

        confirm(m, m.onTick(emptyView(), 20_000));
        m.onTick(emptyView(), 20_250);   // F1: the levels that waited for the confirmations
        // 4,500 + the first 19 levels (14,500) is 19,000, past 18,500: the outer two drop.
        assertEquals(LADDER.subList(0, 18), working(m, Side.BUY).stream().map(OwnOrders.Resting::remaining).toList());
        assertEquals(20, working(m, Side.SELL).size(), "selling reduces the position, so every offer rests");
    }

    @Test
    void nothingMovedWithinTheIntervalMeansNoRequote() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        m.onTick(emptyView(), 1_000);
        assertTrue(m.onTick(view(OPEN - ticks(2), OPEN + ticks(2), -1), 2_000).isEmpty());
    }

    @Test
    void aMoveInTheLastTradeCancelsTheLadderAndReCentresOnIt() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        m.onTick(emptyView(), 1_000);
        long last = OPEN + ticks(5);
        m.onExec(print(last));
        List<Action> out = m.onTick(view(OPEN - ticks(2), OPEN + ticks(2), last), 2_000);

        // A diff, not cancel-all: a 5-tick move puts six old offers of 1,000 (old levels 14 to 19) on new
        // levels of 1,000 at the same price, and six old bids likewise; those twelve stay, 28 are replaced.
        // F1: the 28 cancelled orders count toward the position until confirmed, so the inner new levels
        // go now and the rest after the confirmations, on the next tick.
        assertEquals(28, cancels(out).size());
        assertTrue(news(out).size() < 28, "some posts wait for the confirmations");
        assertEquals(last - ticks(2), side(out, Side.BUY).get(0).priceUnits());
        assertEquals(last + ticks(2), side(out, Side.SELL).get(0).priceUnits());
        confirm(m, out);
        List<Action> rest = m.onTick(view(OPEN - ticks(2), OPEN + ticks(2), last), 2_250);
        assertTrue(cancels(rest).isEmpty());
        assertEquals(28, news(out).size() + news(rest).size(), "28 replaced in all");
        List<OwnOrders.Resting> asks = working(m, Side.SELL);
        assertEquals(20, asks.size());
        for (int i = 0; i < 20; i++) {
            assertEquals(last + ticks(2 + i), asks.get(i).price);
            assertEquals(LADDER.get(i), asks.get(i).remaining());
        }
    }

    @Test
    void anOffTickPegPrintIsNeverUsedAsTheCentre() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        List<Action> out = m.onTick(view(OPEN - ticks(1), OPEN + ticks(1), OPEN + 50), 1_000);
        for (Action a : news(out)) assertTrue(Prices.isOnTick(a.priceUnits()), "price " + a.priceUnits());
        assertEquals(OPEN - ticks(2), side(out, Side.BUY).get(0).priceUnits(), "still centred on the open");
    }

    @Test
    void aCancelInFlightAtADisconnectIsSentAgainAfterResync() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        List<Action> first = m.onTick(emptyView(), 1_000);
        for (Action a : first) m.onExec(accepted(a.clOrdId(), a.side(), a.priceUnits(), a.qty()));
        List<Long> old = first.stream().map(Action::clOrdId).toList();

        // A requote: its cancels and NEWs go into a connection that drops before the venue reads them.
        m.onExec(print(OPEN + ticks(5)));
        List<Action> requote = m.onTick(view(OPEN - ticks(2), OPEN + ticks(2), OPEN + ticks(5)), 2_000);
        List<Long> inFlight = cancels(requote).stream().map(Action::origClOrdId).toList();
        assertTrue(old.containsAll(inFlight));
        assertEquals(28, inFlight.size(), "the twelve old quotes that sit on new levels are kept");
        List<Long> unacked = news(requote).stream().map(Action::clOrdId).toList();

        List<Action> resync = m.onResync();
        assertTrue(news(resync).isEmpty());
        List<Long> targets = cancels(resync).stream().map(Action::origClOrdId).toList();
        assertTrue(targets.containsAll(inFlight), "every quote whose cancel was in flight is cancelled again");
        assertTrue(targets.containsAll(unacked), "every unacknowledged NEW is cancelled");
        assertEquals(inFlight.size() + unacked.size(), targets.size(), "a kept, acknowledged quote is left alone");
    }

    @Test
    void resyncWithEveryQuoteAcknowledgedCancelsNothing() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        for (Action a : m.onTick(emptyView(), 1_000)) {
            m.onExec(accepted(a.clOrdId(), a.side(), a.priceUnits(), a.qty()));
        }
        assertTrue(m.onResync().isEmpty());
    }

    @Test
    void inventoryShiftsTheCentreAgainstThePosition() {
        MarketMakerStrategy m = maker(cfg(new RiskLimits(OPEN, 20, 3_000), 100));
        List<Action> first = m.onTick(emptyView(), 1_000);
        long innerBid = side(first, Side.BUY).get(0).clOrdId();
        m.onExec(fill(9L, innerBid, Side.SELL, OPEN - ticks(2), 100, 0));   // bought 100 at the inner bid
        assertEquals(100, m.ownForTest().position());

        List<Action> out = m.onTick(emptyView(), 20_000);   // stale: refresh
        assertEquals(OPEN - ticks(1) - ticks(2), side(out, Side.BUY).get(0).priceUnits(), "one tick lower when long 100");
        assertEquals(OPEN - ticks(1) + ticks(2), side(out, Side.SELL).get(0).priceUnits());
    }

    @Test
    void quotesOutsideTheBandAreNotSent() {
        // 150 ticks either side, with the default position limit so only the band trims.
        RiskLimits narrow = new RiskLimits(OPEN, 1, MarketMakerStrategy.Config.defaults(OPEN).risk().maxPosition());
        MarketMakerStrategy m = maker(cfg(narrow, 300));
        List<Action> out = m.onTick(view(-1, -1, narrow.highest()), 1_000);
        assertTrue(side(out, Side.SELL).isEmpty(), "every offer would sit above the band");
        assertEquals(20, side(out, Side.BUY).size());
    }

    @Test
    void thePositionLimitTrimsTheLadder() {
        MarketMakerStrategy m = maker(cfg(new RiskLimits(OPEN, 20, 150), 300));
        List<Action> out = m.onTick(emptyView(), 1_000);
        assertEquals(1, side(out, Side.BUY).size(), "100 fits under 150; 100 + 200 does not");
        assertEquals(1, side(out, Side.SELL).size());
    }

    @Test
    void sessionCloseCancelsEveryQuote() {
        MarketMakerStrategy m = maker(MarketMakerStrategy.Config.defaults(OPEN));
        List<Action> out = m.onTick(emptyView(), 1_000);
        List<Action> close = m.onSessionClose();
        assertEquals(40, close.size());
        assertEquals(news(out).stream().map(Action::clOrdId).toList(),
                close.stream().map(Action::origClOrdId).toList());
    }
}
