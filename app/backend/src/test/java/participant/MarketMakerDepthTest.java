package participant;

import model.Side;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.cancels;
import static participant.Fixtures.emptyView;
import static participant.Fixtures.news;
import static participant.Fixtures.print;
import static participant.Fixtures.side;
import static participant.Fixtures.ticks;
import static participant.Fixtures.view;

/**
 * The maker at the P22-6 production depth: 45 levels a side (100, 200, 300, then 300; 13,200 a side)
 * against a limit of 17,000 and an open-order cap of 2 x 45 + 2. The ladder is the bot's own (D10): it is
 * deeper than the venue's smallest BOOK depth and nothing clamps it to the venue.
 */
class MarketMakerDepthTest {

    private static final int LEVELS = 45;

    private static MarketMakerStrategy maker(MarketMakerStrategy.Config c) {
        return new MarketMakerStrategy(c, new Bots.IdSequence(Bots.Owner.MAKER));
    }

    /** The venue accepts every NEW and confirms every CANCEL in {@code out}. */
    private static void venue(MarketMakerStrategy m, List<Action> out) {
        for (Action a : out) {
            if (a.kind() == Action.Kind.NEW) {
                m.onExec(Fixtures.accepted(a.clOrdId(), a.side(), a.priceUnits(), a.qty()));
            } else {
                m.onExec(Fixtures.cancelled(a.origClOrdId()));
            }
        }
    }

    private static List<OwnOrders.Resting> working(MarketMakerStrategy m, Side side) {
        return m.ownForTest().working().stream().filter(r -> r.side == side)
                .sorted((x, y) -> side == Side.BUY ? Long.compare(y.price, x.price) : Long.compare(x.price, y.price))
                .toList();
    }

    private static long total(List<OwnOrders.Resting> rs) {
        return rs.stream().mapToLong(OwnOrders.Resting::remaining).sum();
    }

    /** D10, replacing the P22-5 assertion that the default ladder fit the venue's smallest depth. */
    @Test
    void theProductionLadderIsDeeperThanTheVenuesSmallestDepthAndIsQuotedInFull() {
        assertTrue(LEVELS > event.BookSnapshotEvent.MIN_DEPTH_LEVELS);
        MarketMakerStrategy m = maker(MarketMakerProductionTest.deepProduction());
        List<Action> out = m.onTick(emptyView(), 1_000);
        assertEquals(LEVELS, side(out, Side.BUY).size());
        assertEquals(LEVELS, side(out, Side.SELL).size());
    }

    @Test
    void atFlatTheWholeLadderRestsOnBothSidesInOneEvaluationUnderTheOpenOrderCap() {
        MarketMakerStrategy m = maker(MarketMakerProductionTest.deepProduction(2 * LEVELS + 2));
        List<Action> out = m.onTick(emptyView(), 1_000);
        assertEquals(2 * LEVELS, news(out).size());
        long[] want = MarketMakerStrategy.Config.levelQtys(LEVELS, 300);
        for (Side s : Side.values()) {
            List<Action> posts = side(out, s);
            long sum = 0;
            for (int i = 0; i < LEVELS; i++) {
                assertEquals(want[i], posts.get(i).qty(), s + " level " + i);
                long px = s == Side.BUY ? OPEN - ticks(2 + i) : OPEN + ticks(2 + i);
                assertEquals(px, posts.get(i).priceUnits(), s + " level " + i);
                sum += posts.get(i).qty();
            }
            assertEquals(13_200, sum);
        }
        assertTrue(2 * LEVELS + 2 <= 100, "the production cap of 100 holds it with room");
    }

    /**
     * F5: a 2-tick recentre shifts every price onto an order of the same size in the flat region, so the
     * diff keeps those and replaces only the ends: 4 cancels and 4 posts a side, 41 orders kept a side,
     * all in one evaluation (the 900 shares pending a side leave room under 17,000).
     */
    @Test
    void aTwoTickRecentreReplacesOnlyTheEndsOfTheLadder() {
        MarketMakerStrategy m = maker(MarketMakerProductionTest.deepProduction());
        venue(m, m.onTick(emptyView(), 1_000));
        long last = OPEN + ticks(2);
        m.onExec(print(last));
        List<Action> out = m.onTick(view(OPEN - ticks(2), OPEN + ticks(2), last), 2_000);
        assertEquals(8, cancels(out).size());
        assertEquals(4, side(out, Side.BUY).size());
        assertEquals(4, side(out, Side.SELL).size());
        venue(m, out);
        assertTrue(m.onTick(view(OPEN - ticks(2), OPEN + ticks(2), last), 2_250).isEmpty(), "nothing deferred");
        long[] want = MarketMakerStrategy.Config.levelQtys(LEVELS, 300);
        for (Side s : Side.values()) {
            List<OwnOrders.Resting> rs = working(m, s);
            assertEquals(LEVELS, rs.size());
            for (int i = 0; i < LEVELS; i++) {
                long px = s == Side.BUY ? last - ticks(2 + i) : last + ticks(2 + i);
                assertEquals(px, rs.get(i).price, s + " level " + i);
                assertEquals(want[i], rs.get(i).remaining(), s + " level " + i);
            }
        }
    }

    /**
     * The size step at 1,734 shares long (nearest-lot rounding: the 43 outer bids go from 300 to 200). The
     * 43 cancels count toward the position until confirmed, so 10 posts fit at once and the other 33 go
     * out on the tick after the confirmations (release on confirmation); the bid then rests all 45 levels
     * again, 8,900 shares. The price skew is off here so only the size step moves the ladder.
     */
    @Test
    void theSizeStepPostsWhatFitsAndReleasesTheRestAfterTheConfirmations() {
        MarketMakerStrategy.Config d = MarketMakerProductionTest.deepProduction();
        MarketMakerStrategy.Config c = new MarketMakerStrategy.Config(OPEN, 2, d.levelQtys(), d.volMultiplier(), 2,
                10_000, 0, 0, d.risk(), 1_000, 5, 25, 30, 50, 6_000, 100);
        MarketMakerStrategy m = maker(c);
        venue(m, m.onTick(emptyView(), 1_000));
        m.onExec(Fixtures.position(Bots.Owner.MAKER, 1_800, OPEN));
        List<Action> out = m.onTick(emptyView(), 2_000);
        assertEquals(43, cancels(out).size());
        assertEquals(10, side(out, Side.BUY).size(), "17,000 - 1,800 - 13,200 = 2,000 shares of room: ten 200s");
        assertTrue(side(out, Side.SELL).isEmpty(), "the reducing side keeps its full size");
        venue(m, out);
        List<Action> rest = m.onTick(emptyView(), 2_250);
        assertTrue(cancels(rest).isEmpty());
        assertEquals(33, side(rest, Side.BUY).size());
        venue(m, rest);
        List<OwnOrders.Resting> bids = working(m, Side.BUY);
        assertEquals(LEVELS, bids.size());
        assertEquals(8_900, total(bids));
        assertEquals(13_200, total(working(m, Side.SELL)));
    }
}
