package soak;

import java.util.Map;

/**
 * The P22 targets for one run (D2 with review decisions 1 to 3). Pure.
 *
 * <ul>
 *   <li><b>T1</b> the price stays within ±2% of the open for the whole run.</li>
 *   <li><b>T2</b> neither side is ever empty for more than 2 s (flickers are reported, not judged,
 *       but a flicker is shorter than 2 s anyway).</li>
 *   <li><b>T3</b> the maker never reaches its hard position limit.</li>
 *   <li><b>T4</b> no taker is pinned for more than 10% of the run.</li>
 *   <li><b>T5</b> the time-weighted median levels on each side are at least 80% of the maker's
 *       configured levels per side, exactly: median × 5 ≥ levels × 4.</li>
 * </ul>
 */
public record Targets(boolean t1, boolean t2, boolean t3, boolean t4, boolean t5) {

    public static final long MAX_GAP_NANOS = 2_000_000_000L;

    public static Targets of(PricePath.Summary price, Gaps bid, Gaps ask, LimitTime maker,
                             Map<String, LimitTime> takers, long medianBidLevels, long medianAskLevels,
                             int makerLevels) {
        boolean t2 = bid.longestNanos() <= MAX_GAP_NANOS && ask.longestNanos() <= MAX_GAP_NANOS;
        boolean t4 = takers.values().stream().allMatch(LimitTime::pinnedAtMostTenPercent);
        return new Targets(price.withinTwoPercent(), t2, maker.atLimitNanos() == 0, t4,
                levelsMeet(medianBidLevels, makerLevels) && levelsMeet(medianAskLevels, makerLevels));
    }

    /** T5 for one side. */
    public static boolean levelsMeet(long medianLevels, int makerLevels) {
        return medianLevels * 5 >= (long) makerLevels * 4;
    }

    /** T5's threshold as a number, for the report (8.0 at 10 levels). */
    public static double levelsThreshold(int makerLevels) {
        return makerLevels * 0.8;
    }

    public boolean all() {
        return t1 && t2 && t3 && t4 && t5;
    }
}
