package participant;

import model.Side;
import model.TimeInForce;

import java.util.ArrayList;
import java.util.List;

/**
 * The stabilizer, and from P22-3 the main pull back toward the open. Its fair value is the open
 * (public data from {@code /market/ignition}, refreshed at each session open), optionally blended with
 * a slow moving average of trade prices ({@link RevertSignal#fairValue}). When the last trade runs
 * {@code entryTicks} or more away from fair, it rests a GTC order against the move one tick inside the
 * touch (a bid just above the best bid when price has fallen, an offer just below the best ask when it
 * has risen), sized up the further price has gone. When price comes back within {@code exitTicks} of
 * fair it withdraws the fade and rests a closing order at the touch to flatten what it bought or sold.
 *
 * <p><b>Take path.</b> From {@code takeTicks} away it also takes one fade clip with an IOC at the
 * opposite best, at most once per {@code requoteIntervalMillis}: an active pull, not only a resting one.
 *
 * <p><b>Hold and time stop.</b> No fade or take ever takes the position past the hold level
 * ({@code holdPct} of the limit). Once the position has sat there for {@code holdMillis}, the bot
 * exits: it sends nothing that adds, and rests a reducing order at its own touch (never crossing the
 * spread) until the position is back to half its limit.
 *
 * <p>It keeps at most one working GTC order, and replaces it when the wanted side, price or size
 * changes, or on a cadence. A replacement is sent with its cancel only when it passes the position
 * check with the cancelled order still counted (P22-2 F1); otherwise it waits for the confirmation.
 * Prices are the touch plus or minus whole ticks, inside the risk band.
 */
public final class MeanReversionStrategy implements Strategy {

    public record Config(
            long openUnits,
            double fairHalfLife,     // in trades
            int entryTicks,
            int exitTicks,
            long qtyPerStep,         // size per entryTicks of distance
            long maxStepQty,         // cap on one fade
            long requoteIntervalMillis,
            RiskLimits risk,
            int emaWeightPct,        // P22-3: fair value's weight on the EMA against the open; 0 = the open
            int holdPct,             // P22-3: hold level, percent of the limit; 100 = no hold cap and no time stop
            long holdMillis,         // P22-3: time at the hold level before the time stop exits
            int takeTicks) {         // P22-3: distance from fair for an IOC take; 0 = off

        public Config {
            if (emaWeightPct < 0 || emaWeightPct > 100) {
                throw new IllegalArgumentException("EMA weight must be from 0 to 100: " + emaWeightPct);
            }
            if (holdPct < 1 || holdPct > 100) {
                throw new IllegalArgumentException("hold percent must be from 1 to 100: " + holdPct);
            }
            if (holdMillis <= 0) {
                throw new IllegalArgumentException("hold time must be positive: " + holdMillis);
            }
            if (takeTicks < 0) {
                throw new IllegalArgumentException("take ticks must be >= 0: " + takeTicks);
            }
        }

        /** The pre-P22-3 shape: fair value is the EMA, no hold cap, no time stop, no take path. */
        public Config(long openUnits, double fairHalfLife, int entryTicks, int exitTicks, long qtyPerStep,
                      long maxStepQty, long requoteIntervalMillis, RiskLimits risk) {
            this(openUnits, fairHalfLife, entryTicks, exitTicks, qtyPerStep, maxStepQty, requoteIntervalMillis,
                    risk, 100, 100, 1, 0);
        }

        public static Config defaults(long openUnits) {
            return new Config(openUnits, 200, 6, 2, 100, 400, 4_000,
                    new RiskLimits(openUnits, RiskLimits.DEFAULT_BAND_PERCENT, 2_000), 0, 80, 120_000, 18);
        }
    }

    /** What the bot wants resting: side, price and size. */
    record Want(Side side, long price, long qty) { }

    private final Config cfg;
    private final OwnOrders own;
    private final PriceStats stats;
    private final long holdLevel;

    private long anchor;
    private long heldSince = RevertSignal.NOT_HELD;
    private boolean exiting;
    private long lastQuoteMillis = Long.MIN_VALUE / 2;
    private long lastTakeMillis = Long.MIN_VALUE / 2;

    public MeanReversionStrategy(Config cfg, Bots.IdSequence ids) {
        this.cfg = cfg;
        this.own = new OwnOrders(ids);
        this.stats = new PriceStats(cfg.openUnits(), 4, cfg.fairHalfLife(), 20);
        this.anchor = cfg.openUnits();
        this.holdLevel = RevertSignal.holdLevel(cfg.risk().maxPosition(), cfg.holdPct());
    }

    @Override public String name() { return "REVERT"; }

    @Override public Bots.Owner owner() { return own.ids().owner(); }

    /** The fair value: the open blended with the slow EMA ({@link RevertSignal#fairValue}). */
    double fairValue() {
        return RevertSignal.fairValue(anchor, stats.slow(), cfg.emaWeightPct());
    }

    /** Distance of the last trade from fair, in ticks (positive when price is above fair). */
    double deviationTicks() {
        if (stats.lastTrade() <= 0) {
            return 0;
        }
        return RevertSignal.deviationTicks(stats.lastTrade(), fairValue());
    }

    Want want(MarketView view) {
        long pos = own.position();
        if (exiting) {
            Side side = PositionLean.reducingSide(pos);
            long qty = RevertSignal.exitQty(pos, cfg.risk().maxPosition(), cfg.maxStepQty());
            if (side == null || qty <= 0) {
                return null;
            }
            Long px = atTouch(view, side);
            return px == null ? null : new Want(side, px, qty);
        }
        double dev = deviationTicks();
        if (Math.abs(dev) >= cfg.entryTicks()) {
            Side side = dev > 0 ? Side.SELL : Side.BUY;
            long qty = RevertSignal.capToHold(
                    RevertSignal.fadeQty(dev, cfg.entryTicks(), cfg.qtyPerStep(), cfg.maxStepQty()),
                    side, pos, holdLevel, 0);
            if (qty <= 0) {
                return null;
            }
            Long px = insideTouch(view, side);
            return px == null ? null : new Want(side, px, qty);
        }
        if (Math.abs(dev) <= cfg.exitTicks() && pos != 0) {
            Side side = pos > 0 ? Side.SELL : Side.BUY;
            long qty = Math.min(cfg.maxStepQty(), Math.abs(pos));
            Long px = atTouch(view, side);
            return px == null ? null : new Want(side, px, qty);
        }
        return null;
    }

    @Override
    public List<Action> onTick(MarketView view, long nowMillis) {
        long pos = own.position();
        heldSince = RevertSignal.heldSince(heldSince, pos, holdLevel, nowMillis);
        exiting = RevertSignal.exiting(exiting, pos, cfg.risk().maxPosition(), cfg.holdPct(), heldSince,
                nowMillis, cfg.holdMillis());

        List<Action> out = new ArrayList<>(quote(view, nowMillis));
        Action take = take(view, nowMillis);
        if (take != null) {
            out.add(take);
        }
        return out;
    }

    /** The resting order: keep, replace or withdraw it. */
    private List<Action> quote(MarketView view, long nowMillis) {
        Want want = want(view);
        if (want != null && (!cfg.risk().inBand(want.price())
                || !cfg.risk().allows(want.side(), want.qty(), own.position(), 0))) {
            want = null;
        }
        List<OwnOrders.Resting> working = own.working();
        OwnOrders.Resting current = working.isEmpty() ? null : working.get(0);
        boolean stale = nowMillis - lastQuoteMillis >= cfg.requoteIntervalMillis();
        if (current != null && want != null && current.side == want.side() && current.price == want.price()
                && current.remaining() == want.qty() && !stale) {
            return List.of();
        }
        if (current == null && want == null) {
            return List.of();
        }
        if (!own.resting().isEmpty() && current == null) {
            return List.of();   // a cancel is still in flight; wait for it before posting again
        }
        List<Action> out = new ArrayList<>(own.cancelAll());
        // F1: an order whose cancel is pending still counts until the venue confirms it. A replacement
        // that does not fit with it counted waits; the in-flight wait above posts it after the confirmation.
        if (want != null && cfg.risk().allows(want.side(), want.qty(), own.position(),
                own.restingQty(want.side()))) {
            out.add(own.sent(Action.newLimit(own.ids().next(), want.side(), TimeInForce.GTC, want.price(), want.qty())));
        }
        lastQuoteMillis = nowMillis;
        return out;
    }

    /** The take path: one IOC fade clip at the opposite best, far from fair, never while exiting. */
    private Action take(MarketView view, long nowMillis) {
        if (exiting || cfg.takeTicks() == 0 || nowMillis - lastTakeMillis < cfg.requoteIntervalMillis()) {
            return null;
        }
        double dev = deviationTicks();
        if (Math.abs(dev) < cfg.takeTicks()) {
            return null;
        }
        Side side = dev > 0 ? Side.SELL : Side.BUY;
        long opposite = side == Side.BUY ? view.bestAsk() : view.bestBid();
        if (opposite <= 0 || !cfg.risk().inBand(opposite)) {
            return null;
        }
        long working = own.restingQty(side);
        long clip = RevertSignal.capToHold(
                RevertSignal.fadeQty(dev, cfg.entryTicks(), cfg.qtyPerStep(), cfg.maxStepQty()),
                side, own.position(), holdLevel, working);
        if (clip <= 0 || !cfg.risk().allows(side, clip, own.position(), working)) {
            return null;
        }
        lastTakeMillis = nowMillis;
        return own.sent(Action.newLimit(own.ids().next(), side, TimeInForce.IOC, opposite, clip));
    }

    /** One tick inside the touch on {@code side}'s own side, or joining it when the spread is one tick. */
    private static Long insideTouch(MarketView v, Side side) {
        if (v.bestBid() <= 0 || v.bestAsk() <= 0) {
            return atTouch(v, side);
        }
        if (side == Side.BUY) {
            long px = v.bestBid() + Anchors.ticks(1);
            return px < v.bestAsk() ? px : v.bestBid();
        }
        long px = v.bestAsk() - Anchors.ticks(1);
        return px > v.bestBid() ? px : v.bestAsk();
    }

    /** The best price on {@code side}'s own side, falling back to the far side less one tick. */
    private static Long atTouch(MarketView v, Side side) {
        if (side == Side.BUY) {
            if (v.bestBid() > 0) return v.bestBid();
            if (v.bestAsk() > 0) return v.bestAsk() - Anchors.ticks(1);
        } else {
            if (v.bestAsk() > 0) return v.bestAsk();
            if (v.bestBid() > 0) return v.bestBid() + Anchors.ticks(1);
        }
        return null;
    }

    @Override
    public void onExec(ExecReport e) {
        own.onExec(e);
        stats.onExec(e);
    }

    /** A new day's open (P22-3): becomes the fair value's anchor. Off-tick or non-positive values are ignored. */
    @Override
    public void onAnchor(long openUnits) {
        if (model.Prices.isOnTick(openUnits)) {
            anchor = openUnits;
        }
    }

    // State visibility for tests.
    long anchor() { return anchor; }
    boolean exiting() { return exiting; }
    long holdLevel() { return holdLevel; }

    @Override
    public List<Action> onSessionClose() {
        return own.cancelEverything();
    }

    @Override
    public List<Action> onResync() {
        return own.cancelUncertain();
    }

    @Override
    public boolean hasResting() {
        return !own.resting().isEmpty();
    }

    // Test visibility.
    OwnOrders ownForTest() { return own; }
}
