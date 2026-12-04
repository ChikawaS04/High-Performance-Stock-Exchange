package participant;

import model.Prices;

/**
 * The market maker's fair value (P22-2): a blend of the anchor (the open, refreshed at each session
 * open) and the reference (the last on-tick trade), with the anchor's pull bounded in ticks.
 *
 * <p>The pull is {@code anchorWeightPct} percent of the distance from the reference to the anchor,
 * in whole ticks, clamped to {@code maxPullTicks} either way. Integer arithmetic truncates toward
 * the reference, so the result is always the reference plus a whole number of ticks and lies on the
 * tick; nothing rounds a price. Weight 0 or a bound of 0 gives the last trade only; weight 100 with
 * a bound at least the distance gives the anchor only.
 *
 * <p>The bound keeps the maker's quotes near the market: with it, the inner quote is never more than
 * {@code maxPullTicks} minus the half spread through the last trade. Pure.
 */
final class MakerFairValue {

    private MakerFairValue() { }

    /**
     * @param anchor          the anchor, on the tick
     * @param reference       the last on-tick trade (the open before the first print), on the tick
     * @param anchorWeightPct weight of the anchor, 0 to 100
     * @param maxPullTicks    bound on the pull, in ticks, at least 0
     * @return the fair value, on the tick
     */
    static long of(long anchor, long reference, int anchorWeightPct, int maxPullTicks) {
        if (anchorWeightPct < 0 || anchorWeightPct > 100) {
            throw new IllegalArgumentException("anchor weight must be from 0 to 100: " + anchorWeightPct);
        }
        if (maxPullTicks < 0) {
            throw new IllegalArgumentException("max pull must be >= 0: " + maxPullTicks);
        }
        long distanceTicks = (anchor - reference) / Prices.TICK;
        long pull = distanceTicks * anchorWeightPct / 100;
        pull = Math.max(-maxPullTicks, Math.min(maxPullTicks, pull));
        return reference + pull * Prices.TICK;
    }

    /** The pull alone, in ticks (signed: positive when the anchor is above the reference). */
    static long pullTicks(long anchor, long reference, int anchorWeightPct, int maxPullTicks) {
        return (of(anchor, reference, anchorWeightPct, maxPullTicks) - reference) / Prices.TICK;
    }
}
