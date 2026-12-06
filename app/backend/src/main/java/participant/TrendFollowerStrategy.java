package participant;

import model.Side;
import model.TimeInForce;

import java.util.List;
import java.util.SplittableRandom;

/**
 * Aggressor that follows the trend. It keeps a fast and a slow moving average of trade prices
 * ({@link PriceStats}); while the fast one is above the slow one by at least
 * {@code signalTicks} it is in an up regime and buys, below by the same margin it sells, and in
 * between it is flat and unwinds whatever position it holds.
 *
 * <p>Each order is an IOC priced {@code throughTicks} beyond the opposite best, so it takes
 * liquidity, can sweep a few levels, and never rests. Orders go out at a jittered interval, so the
 * bot reads as a steady stream of aggressive prints in one direction rather than a metronome.
 *
 * <p>The averages start at the open, so the bot does nothing until the market has traded
 * {@code warmupTrades} times and the averages have separated.
 *
 * <p><b>Position lean (P22-3).</b> Above {@code leanStartPct} percent of its limit, an action whose
 * regime would add to the position is sent instead, with a chance growing linearly to certainty at the
 * limit ({@link PositionLean#trendReducePerMille}), as a reducing clip on the other side. When the
 * regime side would not pass the risk check at all (pinned), the reducing clip is always sent. So a
 * bot caught in a persistent regime trades back out instead of waiting for it to turn flat; its
 * position settles near three quarters of the limit rather than at it.
 */
public final class TrendFollowerStrategy implements Strategy {

    public record Config(
            long openUnits,
            double fastHalfLife,      // in trades
            double slowHalfLife,      // in trades
            double signalTicks,       // minimum fast-slow gap, in ticks, to call a trend
            long warmupTrades,
            long qty,
            int throughTicks,
            long minIntervalMillis,
            long maxIntervalMillis,
            RiskLimits risk,
            int leanStartPct) {      // P22-3: lean toward reducing above this percent of the limit; 100 = off

        public Config {
            if (leanStartPct < 1 || leanStartPct > 100) {
                throw new IllegalArgumentException("lean start must be from 1 to 100: " + leanStartPct);
            }
        }

        /** The pre-P22-3 shape: no lean, so a pinned bot waits for a flat regime. */
        public Config(long openUnits, double fastHalfLife, double slowHalfLife, double signalTicks,
                      long warmupTrades, long qty, int throughTicks, long minIntervalMillis,
                      long maxIntervalMillis, RiskLimits risk) {
            this(openUnits, fastHalfLife, slowHalfLife, signalTicks, warmupTrades, qty, throughTicks,
                    minIntervalMillis, maxIntervalMillis, risk, PositionLean.OFF);
        }

        public static Config defaults(long openUnits) {
            return new Config(openUnits, 8, 40, 1.0, 10, 50, 2, 1_500, 3_000,
                    new RiskLimits(openUnits, RiskLimits.DEFAULT_BAND_PERCENT, 1_500), 50);
        }
    }

    public enum Regime { UP, DOWN, FLAT }

    private final Config cfg;
    private final OwnOrders own;
    private final PriceStats stats;
    private final SplittableRandom rnd;

    private long nextActionMillis = Long.MIN_VALUE;

    public TrendFollowerStrategy(Config cfg, Bots.IdSequence ids, SplittableRandom rnd) {
        this.cfg = cfg;
        this.own = new OwnOrders(ids);
        this.stats = new PriceStats(cfg.openUnits(), cfg.fastHalfLife(), cfg.slowHalfLife(), 20);
        this.rnd = rnd;
    }

    @Override public String name() { return "TREND"; }

    @Override public Bots.Owner owner() { return own.ids().owner(); }

    /** The current regime from the averages. */
    public Regime regime() {
        if (stats.trades() < cfg.warmupTrades()) {
            return Regime.FLAT;
        }
        double gapTicks = (stats.fast() - stats.slow()) / model.Prices.TICK;
        if (gapTicks >= cfg.signalTicks()) return Regime.UP;
        if (gapTicks <= -cfg.signalTicks()) return Regime.DOWN;
        return Regime.FLAT;
    }

    @Override
    public List<Action> onTick(MarketView view, long nowMillis) {
        if (nowMillis < nextActionMillis) {
            return List.of();
        }
        Side side;
        long qty = cfg.qty();
        long pos = own.position();
        switch (regime()) {
            case UP -> side = Side.BUY;
            case DOWN -> side = Side.SELL;
            default -> {
                if (pos == 0) {
                    return List.of();
                }
                side = PositionLean.reducingSide(pos);
                qty = Math.min(qty, Math.abs(pos));
            }
        }
        if (pos != 0 && PositionLean.adds(side, pos) && leanReduces(side, qty, pos)) {
            side = PositionLean.reducingSide(pos);
            qty = Math.min(cfg.qty(), Math.abs(pos));
        }
        if (!cfg.risk().allows(side, qty, pos, 0)) {
            return List.of();
        }
        long px;
        if (side == Side.BUY) {
            if (view.bestAsk() <= 0) return List.of();
            px = Math.min(view.bestAsk() + Anchors.ticks(cfg.throughTicks()), cfg.risk().highest());
        } else {
            if (view.bestBid() <= 0) return List.of();
            px = Math.max(view.bestBid() - Anchors.ticks(cfg.throughTicks()), cfg.risk().lowest());
        }
        if (!cfg.risk().inBand(px)) {
            return List.of();
        }
        nextActionMillis = nowMillis + Anchors.between(rnd, cfg.minIntervalMillis(), cfg.maxIntervalMillis());
        return List.of(own.sent(Action.newLimit(own.ids().next(), side, TimeInForce.IOC, px, qty)));
    }

    /**
     * Whether an adding action is sent as a reducing clip instead: always when the adding order would
     * not pass the risk check (pinned), otherwise by the lean's chance. Draws only above the lean start.
     */
    private boolean leanReduces(Side side, long qty, long pos) {
        if (cfg.leanStartPct() == PositionLean.OFF) {
            return false;
        }
        if (!cfg.risk().allows(side, qty, pos, 0)) {
            return true;
        }
        long perMille = PositionLean.trendReducePerMille(pos, cfg.risk().maxPosition(), cfg.leanStartPct());
        return perMille > 0 && rnd.nextInt(1_000) < perMille;
    }

    @Override
    public void onExec(ExecReport e) {
        own.onExec(e);
        stats.onExec(e);
    }

    // Test visibility.
    OwnOrders ownForTest() { return own; }
    PriceStats statsForTest() { return stats; }
}
