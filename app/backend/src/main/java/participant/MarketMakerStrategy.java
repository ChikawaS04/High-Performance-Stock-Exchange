package participant;

import event.ExecutionEventType;
import model.Prices;
import model.Side;
import model.TimeInForce;

import java.util.ArrayList;
import java.util.List;

/**
 * Liquidity provider. Keeps a ladder of GTC quotes resting on both sides of a centre price, so
 * the book and the depth chart have shape, and refreshes the ladder when the centre moves, when
 * the market gets more volatile, or on a cadence.
 *
 * <p><b>Centre (P22-2).</b> The centre is a fair value, {@link MakerFairValue}: the last on-tick
 * trade (the open before the first print) pulled toward the anchor (the open at start, a new day's
 * open after a session open) by {@code anchorWeightPct} percent of the distance, bounded at
 * {@code anchorMaxPullTicks}. It never centres on the book, which holds its own quotes. The centre is
 * then shifted against inventory by the price skew: a long maker lowers both sides.
 *
 * <p><b>Spread.</b> Level {@code i} (0-based) sits {@code half + i} ticks from the centre on each
 * side, where {@code half = baseHalfSpreadTicks + volMultiplier * volatility}, the volatility being
 * the typical tick move between trades. A choppy market widens the maker out.
 *
 * <p><b>Depth.</b> Sizes step up by one lot a level outward from the touch, then hold at a largest
 * level size ({@link Config#levelQtys(int, long)}). The class default, used by tests, is 20 levels
 * capped at 1,000 with a limit of a whole side plus 3,000, so the full ladder rests on both sides while
 * the inventory is within 3,000 of flat; past that, the outer levels on the side that would add
 * inventory drop first. The running bots take their ladder from {@code BotSettings} (P22-6: 45 levels
 * capped at 300, limit 17,000). The ladder is the bot's own and does not follow the venue's BOOK depth
 * (D10): a deeper book is only truncated for display.
 *
 * <p><b>Inventory (P22-2).</b> Size asymmetry is the main tool, {@link MakerInventory}: the side
 * that would add inventory is quoted smaller, more steeply above the soft limit, never below one lot
 * a level; the reducing side keeps its full size. The position limit stays the backstop: as
 * {@link RiskLimits} counts working quantity as filled, the adding side loses its outer levels as the
 * position nears the limit, and quotes nothing at it.
 *
 * <p><b>Requote (P22-2).</b> The ladder re-centres when the centre moves {@code requoteMoveTicks},
 * when the half spread changes, or every {@code requoteIntervalMillis}; between re-centres it stays
 * where it is. It is re-evaluated on a re-centre, when inventory changes a level's size by a lot, or
 * when a side has no working order, at most once per {@code minRequoteGapMillis}; an empty side is
 * refilled on the next tick even inside the gap. Each evaluation sends only the difference,
 * {@link LadderDiff}: unchanged levels stay, and the order of cancels and posts never leaves a side
 * of the maker's own quotes empty or crosses them, and passes the risk gate step by step. As the gate
 * counts an order whose cancel is pending toward the position until the venue confirms it (F1), a post
 * that needs that room waits: the side, if it emptied, is refilled after the confirmation by the
 * empty-side rule; otherwise the next evaluation after the gap posts it.
 *
 * <p><b>Release on confirmation (P22-4, P22-2 decision 5).</b> When an evaluation keeps posts out only
 * because of cancel-pending quantity, the first tick after any of the maker's cancels is confirmed
 * re-plans them inside the gap: on the ladder already quoted, with no cancel, it sends only the posts that
 * ladder still wants and the gate allows. If the quoted centre or half spread changed in the meantime, or
 * the current centre or half spread would re-centre the ladder, it sends nothing extra and leaves it to
 * the normal triggers. A release does not restart the gap, so the gap still holds for every other
 * requote.
 *
 * <p>Every price is the on-tick centre plus a whole number of ticks. A quote outside the risk band,
 * or one that would take the position past its limit, is not sent.
 */
public final class MarketMakerStrategy implements Strategy {

    public record Config(
            long openUnits,
            int baseHalfSpreadTicks,     // distance from centre to the first level
            long[] levelQtys,            // size per level, inner first; its length is the depth
            double volMultiplier,        // extra half-spread ticks per tick of volatility
            int requoteMoveTicks,        // re-centre when the centre moves this many ticks
            long requoteIntervalMillis,  // re-centre at least this often
            long skewClipQty,            // inventory per tick of centre skew
            int maxSkewTicks,
            RiskLimits risk,
            long minRequoteGapMillis,    // at most one requote per gap (P16-5); 0 = no gap
            int anchorMaxPullTicks,      // bound on the fair value's pull toward the anchor, in ticks; 0 = off
            int anchorWeightPct,         // fair value: weight of the anchor against the last trade (P22-2)
            int softLimitPct,            // soft limit, percent of the position limit; 100 = no size skew
            int sizeSkewPct,             // adding-side size shrink at the soft limit, percent
            long maxOrderQty,            // the risk gate's largest order, mirrored so it never refuses
            int maxOpenOrders) {         // the risk gate's GTC open-order cap, mirrored likewise

        public Config {
            if (levelQtys.length == 0) {
                throw new IllegalArgumentException("the ladder needs at least one level");
            }
            if (minRequoteGapMillis < 0) {
                throw new IllegalArgumentException("min requote gap must be >= 0: " + minRequoteGapMillis);
            }
            if (anchorMaxPullTicks < 0) {
                throw new IllegalArgumentException("anchor max pull must be >= 0: " + anchorMaxPullTicks);
            }
            if (anchorWeightPct < 0 || anchorWeightPct > 100) {
                throw new IllegalArgumentException("anchor weight must be from 0 to 100: " + anchorWeightPct);
            }
            if (softLimitPct < 1 || softLimitPct > 100) {
                throw new IllegalArgumentException("soft limit must be from 1 to 100: " + softLimitPct);
            }
            if (sizeSkewPct < 0 || sizeSkewPct > 100) {
                throw new IllegalArgumentException("size skew must be from 0 to 100: " + sizeSkewPct);
            }
            if (maxOrderQty <= 0 || maxOpenOrders <= 0) {
                throw new IllegalArgumentException("max order qty and max open orders must be positive: "
                        + maxOrderQty + ", " + maxOpenOrders);
            }
        }

        /**
         * The pre-P16-5 shape: no requote gap, no anchor pull, no size skew and no gate mirror
         * (the price skew and the diff requote still apply).
         */
        public Config(long openUnits, int baseHalfSpreadTicks, long[] levelQtys, double volMultiplier,
                      int requoteMoveTicks, long requoteIntervalMillis, long skewClipQty, int maxSkewTicks,
                      RiskLimits risk) {
            this(openUnits, baseHalfSpreadTicks, levelQtys, volMultiplier, requoteMoveTicks,
                    requoteIntervalMillis, skewClipQty, maxSkewTicks, risk, 0L, 0, 0, 100, 0,
                    Long.MAX_VALUE, Integer.MAX_VALUE);
        }

        /**
         * Levels per side in the class default ladder, a test fixture (20, the BOOK wire cap before
         * P22-5). The running bots' ladder comes from {@code BotSettings}; neither follows the venue's
         * configurable depth (D10).
         */
        public static final int DEFAULT_LEVELS = 20;

        /** The largest level size of the class default ladder and of {@link #levelQtys(int)}. */
        public static final long DEFAULT_LEVEL_MAX_QTY = 1_000;

        /**
         * Inventory range, either side of flat, in which the full default ladder still rests on
         * both sides. It is the pre-deepening position limit, kept as the range in which the book
         * stays full.
         */
        public static final long FULL_LADDER_INVENTORY = 3_000;

        public static Config defaults(long openUnits) {
            long[] qtys = defaultLevelQtys();
            return new Config(openUnits, 2, qtys, 1.0, 2, 10_000, 300, 10,
                    new RiskLimits(openUnits, RiskLimits.DEFAULT_BAND_PERCENT, defaultMaxPosition(qtys)));
        }

        /**
         * The default ladder: 100, 200, ..., 1000 over the first ten levels, then 1000 for the
         * remaining ten, so size steps up outward from the touch and then flattens. 15,500 a side.
         */
        static long[] defaultLevelQtys() {
            return levelQtys(DEFAULT_LEVELS);
        }

        /** The first {@code levels} levels of the same shape (100, 200, ... capped at 1000). */
        static long[] levelQtys(int levels) {
            return levelQtys(levels, DEFAULT_LEVEL_MAX_QTY);
        }

        /**
         * {@code levels} levels growing by one lot a level from the touch (100, 200, 300, ...) and
         * held at {@code maxQty} from there out (P22-6). {@code maxQty} is whole lots, at least one.
         */
        static long[] levelQtys(int levels, long maxQty) {
            if (levels < 1) {
                throw new IllegalArgumentException("levels must be >= 1: " + levels);
            }
            if (maxQty < MakerInventory.LOT || maxQty % MakerInventory.LOT != 0) {
                throw new IllegalArgumentException("the largest level size must be a whole number of lots: " + maxQty);
            }
            long[] qtys = new long[levels];
            for (int i = 0; i < levels; i++) {
                qtys[i] = Math.min(MakerInventory.LOT * (i + 1), maxQty);
            }
            return qtys;
        }

        /**
         * RiskLimits counts the ladder's working quantity on a side as if it filled, so the limit
         * must cover a whole side plus the inventory range: the sum of the ladder plus
         * {@link #FULL_LADDER_INVENTORY} (18,500 for the default ladder).
         */
        static long defaultMaxPosition(long[] qtys) {
            long side = 0;
            for (long q : qtys) {
                side += q;
            }
            return side + FULL_LADDER_INVENTORY;
        }
    }

    private final Config cfg;
    private final OwnOrders own;
    private final PriceStats stats;
    private final LadderDiff.Limits limits;

    private long reference;          // last on-tick trade, the open before the first print
    private long anchor;             // the fair value's anchor: the open at start, a new day's open later
    private long quotedCentre = -1;  // the centre and half of the ladder on the book: sticky between re-centres
    private long quotedHalf = -1;
    private long[] quotedBidQtys;
    private long[] quotedAskQtys;
    private long lastEvalMillis = Long.MIN_VALUE / 2;      // last full requote evaluation (the min gap)
    private long lastRecentreMillis = Long.MIN_VALUE / 2;  // last re-centre (the refresh interval)
    private boolean releaseArmed;    // posts were kept out only by cancel-pending quantity
    private boolean cancelConfirmed; // one of the maker's cancels was confirmed since the release armed
    private long releaseCentre;      // the ladder those posts belong to
    private long releaseHalf;

    public MarketMakerStrategy(Config cfg, Bots.IdSequence ids) {
        this.cfg = cfg;
        this.own = new OwnOrders(ids);
        this.stats = new PriceStats(cfg.openUnits(), 8, 40, 20);
        this.limits = new LadderDiff.Limits(cfg.risk(), cfg.maxOrderQty(), cfg.maxOpenOrders());
        this.reference = cfg.openUnits();
        this.anchor = cfg.openUnits();
    }

    @Override public String name() { return "MAKER"; }

    @Override public Bots.Owner owner() { return own.ids().owner(); }

    @Override
    public List<Action> onTick(MarketView view, long nowMillis) {
        reference = Anchors.reference(view, reference);
        long centre = fairValue() - Anchors.ticks(skewTicks());
        long half = cfg.baseHalfSpreadTicks() + Math.round(cfg.volMultiplier() * stats.volTicks());
        long position = own.position();
        long max = cfg.risk().maxPosition();
        long[] bidQtys = MakerInventory.ladder(cfg.levelQtys(),
                MakerInventory.sidePct(Side.BUY, position, max, cfg.softLimitPct(), cfg.sizeSkewPct()));
        long[] askQtys = MakerInventory.ladder(cfg.levelQtys(),
                MakerInventory.sidePct(Side.SELL, position, max, cfg.softLimitPct(), cfg.sizeSkewPct()));

        boolean first = quotedCentre < 0;
        boolean moved = !first && Math.abs(centre - quotedCentre) >= Anchors.ticks(cfg.requoteMoveTicks());
        boolean widened = half != quotedHalf;
        boolean stale = nowMillis - lastRecentreMillis >= cfg.requoteIntervalMillis();
        boolean recentre = first || moved || widened || stale;
        boolean sizesChanged = !first && (differByALot(bidQtys, quotedBidQtys) || differByALot(askQtys, quotedAskQtys));
        List<LadderDiff.Working> working = working();
        boolean bidEmpty = noneOn(working, Side.BUY);
        boolean askEmpty = noneOn(working, Side.SELL);

        boolean inGap = nowMillis - lastEvalMillis < cfg.minRequoteGapMillis();
        if (releaseArmed && cancelConfirmed) {
            releaseArmed = false;
            cancelConfirmed = false;
            boolean sameLadder = !first && quotedCentre == releaseCentre && quotedHalf == releaseHalf;
            if (inGap && sameLadder && !moved && !widened) {
                return release(bidQtys, askQtys, position);
            }
        }

        if (!recentre && !sizesChanged && !bidEmpty && !askEmpty) {
            return List.of();
        }

        if (inGap) {
            // P22-2 A1: a side with no working order is refilled at once, inside the gap, on the ladder
            // already on the book; nothing is cancelled and the other side is untouched.
            if (first || !(bidEmpty || askEmpty)) {
                return List.of();
            }
            List<Action> out = new ArrayList<>();
            if (bidEmpty) out.addAll(toActions(plan(working, quotedCentre, quotedHalf, bidQtys, askQtys, position, Side.BUY).steps()));
            if (askEmpty) out.addAll(toActions(plan(working(), quotedCentre, quotedHalf, bidQtys, askQtys, position, Side.SELL).steps()));
            return out;
        }

        long c = recentre ? centre : quotedCentre;
        long h = recentre ? half : quotedHalf;
        LadderDiff.Result r = plan(working, c, h, bidQtys, askQtys, position, null);
        List<Action> out = toActions(r.steps());
        quotedCentre = c;
        quotedHalf = h;
        // P22-2 F1: a post kept out until its cancels are confirmed leaves the ladder short. Forgetting the
        // quoted sizes makes the sizes-changed trigger fire at the next evaluation, after the min gap, which
        // posts it once the venue has confirmed the cancels.
        quotedBidQtys = r.deferred() == 0 ? bidQtys : null;
        quotedAskQtys = r.deferred() == 0 ? askQtys : null;
        arm(r.pendingDeferred() > 0, c, h);
        lastEvalMillis = nowMillis;
        if (recentre) {
            lastRecentreMillis = nowMillis;
        }
        return out;
    }

    /**
     * Release on confirmation: the posts the quoted ladder still wants, side by side with every working order
     * left in place and no cancel, each checked against the gate rule. Re-arms while cancel-pending quantity
     * still keeps some out; when nothing is left out the quoted sizes are current again.
     */
    private List<Action> release(long[] bidQtys, long[] askQtys, long position) {
        LadderDiff.Result bid = plan(working(), quotedCentre, quotedHalf, bidQtys, askQtys, position, Side.BUY);
        List<Action> out = new ArrayList<>(toActions(bid.steps()));
        LadderDiff.Result ask = plan(working(), quotedCentre, quotedHalf, bidQtys, askQtys, position, Side.SELL);
        out.addAll(toActions(ask.steps()));
        if (bid.deferred() == 0 && ask.deferred() == 0) {
            quotedBidQtys = bidQtys;
            quotedAskQtys = askQtys;
        }
        arm(bid.pendingDeferred() + ask.pendingDeferred() > 0, quotedCentre, quotedHalf);
        return out;
    }

    private void arm(boolean armed, long centre, long half) {
        releaseArmed = armed;
        cancelConfirmed = false;
        releaseCentre = centre;
        releaseHalf = half;
    }

    private LadderDiff.Result plan(List<LadderDiff.Working> working, long centre, long half,
                                   long[] bidQtys, long[] askQtys, long position, Side onlySide) {
        int n = cfg.levelQtys().length;
        long[] bidPx = new long[n];
        long[] askPx = new long[n];
        for (int i = 0; i < n; i++) {
            bidPx[i] = centre - Anchors.ticks(half + i);
            askPx[i] = centre + Anchors.ticks(half + i);
        }
        long pendingBid = own.restingQty(Side.BUY) - own.workingQty(Side.BUY);
        long pendingAsk = own.restingQty(Side.SELL) - own.workingQty(Side.SELL);
        return LadderDiff.plan(working, pendingBid, pendingAsk, bidPx, bidQtys, askPx, askQtys, position, limits, onlySide);
    }

    private List<Action> toActions(List<LadderDiff.Step> steps) {
        List<Action> out = new ArrayList<>(steps.size());
        for (LadderDiff.Step s : steps) {
            if (s.isCancel()) {
                Action a = own.cancel(s.id());
                if (a != null) out.add(a);
            } else {
                out.add(own.sent(Action.newLimit(own.ids().next(), s.side(), TimeInForce.GTC, s.price(), s.qty())));
            }
        }
        return out;
    }

    private List<LadderDiff.Working> working() {
        List<LadderDiff.Working> out = new ArrayList<>();
        for (OwnOrders.Resting r : own.working()) {
            out.add(new LadderDiff.Working(r.id, r.side, r.price, r.remaining()));
        }
        return out;
    }

    private static boolean noneOn(List<LadderDiff.Working> working, Side side) {
        for (LadderDiff.Working w : working) {
            if (w.side() == side) return false;
        }
        return true;
    }

    private static boolean differByALot(long[] a, long[] b) {
        if (b == null || a.length != b.length) return true;
        for (int i = 0; i < a.length; i++) {
            if (Math.abs(a[i] - b[i]) >= MakerInventory.LOT) return true;
        }
        return false;
    }

    @Override
    public void onExec(ExecReport e) {
        if (releaseArmed && e.execType() == ExecutionEventType.ORDER_CANCELLED && cancelWasPending(e.orderId())) {
            cancelConfirmed = true;
        }
        own.onExec(e);
        stats.onExec(e);
    }

    private boolean cancelWasPending(long orderId) {
        for (OwnOrders.Resting r : own.resting()) {
            if (r.id == orderId) return r.cancelPending();
        }
        return false;
    }

    @Override
    public List<Action> onSessionClose() {
        quotedCentre = -1;
        releaseArmed = false;
        cancelConfirmed = false;
        return own.cancelEverything();
    }

    @Override
    public boolean hasResting() {
        return !own.resting().isEmpty();
    }

    /**
     * After a reconnect's catch-up: cancel every order whose fate is uncertain, the unacknowledged ones and
     * the ones whose cancel was in flight when the connection dropped. A requote skips an order with a
     * cancel pending, so without this a cancel lost at a venue restart would leave that quote resting at
     * its old price until the session closes.
     */
    @Override
    public List<Action> onResync() {
        return own.cancelUncertain();
    }

    /** A new day's open (P16-5): becomes the fair value's anchor. Off-tick or non-positive values are ignored. */
    @Override
    public void onAnchor(long openUnits) {
        if (Prices.isOnTick(openUnits)) {
            anchor = openUnits;
        }
    }

    /** The current anchor. */
    long anchor() {
        return anchor;
    }

    /** The fair value (P22-2): the anchor and the last on-tick trade blended, the pull bounded. */
    long fairValue() {
        return MakerFairValue.of(anchor, reference, cfg.anchorWeightPct(), cfg.anchorMaxPullTicks());
    }

    /** The fair value's pull toward the anchor in ticks, signed: positive when the anchor is above. */
    long pullTicks() {
        return MakerFairValue.pullTicks(anchor, reference, cfg.anchorWeightPct(), cfg.anchorMaxPullTicks());
    }

    /** Net inventory as a centre shift in ticks, clamped. Positive when long. */
    long skewTicks() {
        return MakerInventory.skewTicks(own.position(), cfg.skewClipQty(), cfg.maxSkewTicks());
    }

    // Test visibility.
    OwnOrders ownForTest() { return own; }
}
