package soak;

/**
 * How long one bot spent near its position limit over a window (P22-1, review decision 1). Pure.
 *
 * <ul>
 *   <li><b>At the hard limit:</b> |position| ≥ limit.</li>
 *   <li><b>Pinned:</b> |position| > limit − minOrder, so the bot's smallest order on the side that
 *       adds inventory could not pass its gate. Every hard-limit moment is also pinned.</li>
 *   <li><b>Above half:</b> |position| > limit / 2 (exactly: 2 × |position| > limit).</li>
 * </ul>
 *
 * @param minOrder the bot's smallest order on the adding side, in shares
 */
public record LimitTime(long limit, long minOrder, long windowNanos, long atLimitNanos, long pinnedNanos,
                        long aboveHalfNanos) {

    public static LimitTime of(StepSeries.Window position, long limit, long minOrder) {
        if (limit <= 0 || minOrder <= 0) {
            throw new IllegalArgumentException("limit and minimum order must be positive: " + limit + ", " + minOrder);
        }
        return new LimitTime(limit, minOrder, position.durationNanos(),
                position.timeWhere(p -> Math.abs(p) >= limit),
                position.timeWhere(p -> Math.abs(p) > limit - minOrder),
                position.timeWhere(p -> 2 * Math.abs(p) > limit));
    }

    public double atLimitFraction() {
        return fraction(atLimitNanos);
    }

    public double pinnedFraction() {
        return fraction(pinnedNanos);
    }

    public double aboveHalfFraction() {
        return fraction(aboveHalfNanos);
    }

    private double fraction(long nanos) {
        return windowNanos == 0 ? 0 : (double) nanos / windowNanos;
    }

    /** T4 for one taker: pinned for at most 10% of the run, exactly: pinned × 10 ≤ window. */
    public boolean pinnedAtMostTenPercent() {
        return pinnedNanos * 10 <= windowNanos;
    }
}
