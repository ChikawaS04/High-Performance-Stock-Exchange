package participant;

import model.Side;

/**
 * How a taker leans toward flattening as its position fills its limit (P22-3, D4), pure functions of
 * position, limit and settings. Integer arithmetic, so a run is the same on every machine.
 *
 * <p>The lean starts at {@code startPct} percent of the limit: at or below it there is no lean at all,
 * the way a desk trades freely while it has room. Above it the weight grows linearly to its full
 * strength at {@code fullPct}. A start of 100 turns the lean off. Every rule is symmetric: a short
 * position leans exactly as the same long position does, toward the other side.
 */
final class PositionLean {

    /** Off: a start at the limit itself never leans. */
    static final int OFF = 100;

    /** Inst's lean reaches its full strength this many percentage points above its start. */
    static final int INST_RAMP_PCT = 10;

    private PositionLean() { }

    /**
     * The lean's weight, per mille: 0 while |position| is at or below {@code startPct} percent of the
     * limit, rising linearly to 1000 at {@code fullPct} percent, and 1000 beyond.
     *
     * @param startPct 1 to 100; 100 = off
     * @param fullPct  {@code startPct} to 100
     */
    static long weightPerMille(long position, long limit, int startPct, int fullPct) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive: " + limit);
        }
        if (startPct < 1 || startPct > 100) {
            throw new IllegalArgumentException("lean start must be from 1 to 100: " + startPct);
        }
        if (fullPct < startPct || fullPct > 100) {
            throw new IllegalArgumentException("lean full must be from " + startPct + " to 100: " + fullPct);
        }
        if (startPct == OFF) {
            return 0;
        }
        long used = Math.abs(position) * 1_000L / limit;   // per mille of the limit, truncated
        long start = startPct * 10L;
        long full = fullPct * 10L;
        if (used <= start) {
            return 0;
        }
        if (used >= full) {
            return 1_000;
        }
        return (used - start) * 1_000L / (full - start);
    }

    /** The side that brings {@code position} toward zero; null when flat. */
    static Side reducingSide(long position) {
        if (position > 0) return Side.SELL;
        if (position < 0) return Side.BUY;
        return null;
    }

    /** True when trading {@code side} would take |position| further from zero (flat counts as adding). */
    static boolean adds(Side side, long position) {
        return side != reducingSide(position);
    }

    /**
     * Inst: the chance, in percent, that a new campaign takes the reducing side. 50 at or below the
     * start (no lean), rising linearly to {@code maxPct} at {@link #INST_RAMP_PCT} points above it.
     *
     * @param maxPct 50 to 100
     */
    static int instReducePct(long position, long limit, int startPct, int maxPct) {
        if (maxPct < 50 || maxPct > 100) {
            throw new IllegalArgumentException("inst lean max must be from 50 to 100: " + maxPct);
        }
        int full = Math.min(100, startPct + INST_RAMP_PCT);
        long w = weightPerMille(position, limit, startPct, full);
        return (int) (50 + (maxPct - 50) * w / 1_000);
    }

    /**
     * Inst: the largest campaign on {@code side} that keeps the position at least {@code margin} short
     * of the limit, whichever way it ends: limit − margin − the position signed toward {@code side}.
     * Never negative.
     */
    static long campaignCap(Side side, long position, long limit, long margin) {
        long toward = side == Side.BUY ? position : -position;
        return Math.max(0, limit - margin - toward);
    }

    /** Trend: the chance, per mille, that an action whose regime side adds is sent as a reducing clip. */
    static long trendReducePerMille(long position, long limit, int startPct) {
        return weightPerMille(position, limit, startPct, 100);
    }
}
