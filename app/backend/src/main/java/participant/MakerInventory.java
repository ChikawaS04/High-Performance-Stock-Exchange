package participant;

import model.Side;

/**
 * The market maker's inventory controls (P22-2), pure functions of position, limit and settings.
 *
 * <p><b>Size asymmetry, the main tool.</b> The side that would add inventory (the bid when long, the
 * ask when short) is quoted at a percentage of the ladder's size. Below the soft limit the shrink grows
 * linearly from 0 at flat to {@code sizeSkewPct} at the soft limit; above it, the shrink grows faster,
 * from {@code sizeSkewPct} to 100 at the hard limit. The reducing side is always quoted at full size.
 * Each level is rounded to the nearest whole lot and keeps at least one {@link #LOT}, so the maker
 * never pulls a side by itself; at the hard limit {@link RiskLimits} refuses the adding side, and
 * that stays the backstop.
 *
 * <p><b>Price skew.</b> Both quotes shift against inventory by one tick per {@code skewClip} shares,
 * clamped to {@code maxSkewTicks}: a long maker lowers both its bid and its ask.
 *
 * <p>All integer arithmetic, so the result is the same on every run.
 */
final class MakerInventory {

    /** The smallest level size: the innermost ladder level, and the soak's maker minimum order. */
    static final long LOT = 100;

    private MakerInventory() { }

    /** Net inventory as a centre shift in ticks, clamped. Positive when long; 0 when the clip is off. */
    static long skewTicks(long position, long skewClip, int maxSkewTicks) {
        if (skewClip <= 0) {
            return 0;
        }
        long ticks = position / skewClip;
        return Math.max(-maxSkewTicks, Math.min(maxSkewTicks, ticks));
    }

    /**
     * The size percentage for the side that would add inventory.
     *
     * @param position     net position, + = long
     * @param maxPosition  the hard limit, positive
     * @param softLimitPct the soft limit as a percent of the hard limit, 1 to 100; 100 = no shrink
     * @param sizeSkewPct  the shrink at the soft limit, 0 to 100
     * @return 0 to 100
     */
    static int addingSidePct(long position, long maxPosition, int softLimitPct, int sizeSkewPct) {
        if (maxPosition <= 0) {
            throw new IllegalArgumentException("max position must be positive: " + maxPosition);
        }
        if (softLimitPct < 1 || softLimitPct > 100) {
            throw new IllegalArgumentException("soft limit must be from 1 to 100: " + softLimitPct);
        }
        if (sizeSkewPct < 0 || sizeSkewPct > 100) {
            throw new IllegalArgumentException("size skew must be from 0 to 100: " + sizeSkewPct);
        }
        if (softLimitPct == 100) {
            return 100;
        }
        long u = Math.min(1_000L, Math.abs(position) * 1_000L / maxPosition);   // per mille of the limit
        long soft = softLimitPct * 10L;                                          // per mille
        long shrinkPerMille;
        if (u <= soft) {
            shrinkPerMille = sizeSkewPct * 10L * u / soft;
        } else {
            shrinkPerMille = sizeSkewPct * 10L + (1_000L - sizeSkewPct * 10L) * (u - soft) / (1_000L - soft);
        }
        long pct = 100 - shrinkPerMille / 10;
        return (int) Math.max(0, Math.min(100, pct));
    }

    /** The size percentage for {@code side}: the adding side shrinks, the reducing side (and flat) is 100. */
    static int sidePct(Side side, long position, long maxPosition, int softLimitPct, int sizeSkewPct) {
        boolean adding = (side == Side.BUY) ? position > 0 : position < 0;
        return adding ? addingSidePct(position, maxPosition, softLimitPct, sizeSkewPct) : 100;
    }

    /**
     * {@code baseQty} scaled to {@code pct}, rounded to the nearest whole lot (a half lot rounds up),
     * never below one lot (P22-6). Nearest rather than down: on a run of equal levels, rounding down
     * would cut every one of them by a lot as soon as the position left flat, and size them back at
     * every zero crossing; to the nearest lot the size follows the linear shrink on average and stays
     * full near flat.
     */
    static long levelQty(long baseQty, int pct) {
        long lots = (baseQty * pct + 50 * LOT) / (100 * LOT);
        return Math.max(LOT, lots * LOT);
    }

    /** A whole ladder side at {@code pct}. */
    static long[] ladder(long[] baseQtys, int pct) {
        long[] out = new long[baseQtys.length];
        for (int i = 0; i < baseQtys.length; i++) {
            out[i] = pct >= 100 ? baseQtys[i] : levelQty(baseQtys[i], pct);
        }
        return out;
    }
}
