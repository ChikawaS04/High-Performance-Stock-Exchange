package participant;

import model.Prices;
import model.Side;

/**
 * The revert bot's signal and sizing (P22-3, D4), pure functions.
 *
 * <p><b>Fair value.</b> The open (public data from {@code /market/ignition}, refreshed at each session
 * open), optionally blended with the bot's slow trade EMA: {@code anchor + w × (ema − anchor)}. At
 * {@code w = 0} it is the open, so the bot pulls back toward the open however far the market has
 * drifted; at 100 it is the EMA alone, the pre-P22-3 behaviour. A double: it is a signal, and no
 * order is ever priced from it.
 *
 * <p><b>Strength.</b> The fade grows by {@code qtyPerStep} for each {@code entryTicks} of distance
 * from fair, up to {@code maxStepQty}, and is then cut so that it can never take the position past
 * the hold level ({@code holdPct} of the limit).
 *
 * <p><b>Time stop.</b> Once the position has sat at the hold level (no room for one more lot) for
 * {@code holdMillis}, the bot exits: it rests reducing orders at its own touch until the position is
 * back to half its limit, then fades again. A desk cuts a mean-reversion position that does not come
 * back rather than holding it all day; the bot is never left stuck at its limit.
 */
final class RevertSignal {

    /** The smallest fade: one lot. Room for less than this at the hold level counts as full. */
    static final long LOT = 100;

    /** {@link #heldSince} when the position is not at the hold level. */
    static final long NOT_HELD = Long.MIN_VALUE;

    private RevertSignal() { }

    /** {@code anchor + emaWeightPct% × (ema − anchor)}, in price units (a signal, not a price). */
    static double fairValue(long anchor, double ema, int emaWeightPct) {
        if (emaWeightPct < 0 || emaWeightPct > 100) {
            throw new IllegalArgumentException("EMA weight must be from 0 to 100: " + emaWeightPct);
        }
        return anchor + emaWeightPct * (ema - anchor) / 100.0;
    }

    /** Signed distance of {@code last} from {@code fair}, in ticks (positive above fair). */
    static double deviationTicks(long last, double fair) {
        return (last - fair) / Prices.TICK;
    }

    /** One step per {@code entryTicks} of |deviation|, {@code qtyPerStep} each, at most {@code maxStepQty}. */
    static long fadeQty(double devTicks, int entryTicks, long qtyPerStep, long maxStepQty) {
        if (entryTicks <= 0 || qtyPerStep <= 0 || maxStepQty <= 0) {
            throw new IllegalArgumentException("entry ticks, step and max step must be positive");
        }
        long steps = (long) (Math.abs(devTicks) / entryTicks);
        return Math.min(maxStepQty, steps * qtyPerStep);
    }

    /** The hold level: {@code holdPct} percent of the limit. */
    static long holdLevel(long limit, int holdPct) {
        if (holdPct < 1 || holdPct > 100) {
            throw new IllegalArgumentException("hold percent must be from 1 to 100: " + holdPct);
        }
        return limit * holdPct / 100;
    }

    /**
     * {@code qty} cut so that the position, with {@code alsoWorking} already resting on {@code side}
     * counted as filled, stays within the hold level either way; rounded down to whole lots, 0 when
     * there is no room for one lot. An order that reduces |position| is cut only where it would cross
     * flat and run past the hold level on the far side.
     */
    static long capToHold(long qty, Side side, long position, long holdLevel, long alsoWorking) {
        long toward = side == Side.BUY ? position : -position;
        long room = holdLevel - toward - alsoWorking;
        long capped = Math.min(qty, room);
        return Math.max(0, capped / LOT * LOT);
    }

    /** True when the position has no room for one more lot before the hold level. */
    static boolean atHold(long position, long holdLevel) {
        return Math.abs(position) + LOT > holdLevel;
    }

    /** When the position reached the hold level: unchanged while it stays there, {@link #NOT_HELD} once it leaves. */
    static long heldSince(long previous, long position, long holdLevel, long nowMillis) {
        if (!atHold(position, holdLevel)) {
            return NOT_HELD;
        }
        return previous == NOT_HELD ? nowMillis : previous;
    }

    /**
     * The time stop. Enters once the position has been held at the hold level for {@code holdMillis};
     * stays until |position| is back to half the limit. Off when {@code holdPct} is 100.
     */
    static boolean exiting(boolean wasExiting, long position, long limit, int holdPct, long heldSince,
                           long nowMillis, long holdMillis) {
        if (holdPct >= 100) {
            return false;
        }
        if (wasExiting) {
            return Math.abs(position) > limit / 2;
        }
        return heldSince != NOT_HELD && nowMillis - heldSince >= holdMillis;
    }

    /** The exit order's size: at most {@code maxStepQty}, never past half the limit. 0 at or below half. */
    static long exitQty(long position, long limit, long maxStepQty) {
        return Math.max(0, Math.min(maxStepQty, Math.abs(position) - limit / 2));
    }
}
