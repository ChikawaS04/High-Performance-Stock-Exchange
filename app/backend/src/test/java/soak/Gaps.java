package soak;

/**
 * Empty-side gaps of one book side over a window (P22-1, D1 and review decision 3). A gap is a
 * stretch in which the side had no level. Gaps shorter than {@link #FLICKER_NANOS} are flickers,
 * counted and reported but not judged; T2 is judged on the longest gap of any length. Pure.
 *
 * @param count         gaps of {@link #FLICKER_NANOS} or longer
 * @param totalNanos    their total length
 * @param longestNanos  the longest gap of any length (0 when the side was never empty)
 * @param flickers      gaps shorter than {@link #FLICKER_NANOS}
 */
public record Gaps(int count, long totalNanos, long longestNanos, int flickers) {

    public static final long FLICKER_NANOS = 50_000_000L;

    /**
     * The gaps of a series whose value is the side's level count (0 = empty), clipped to the
     * window. A gap open at either edge of the window is cut there.
     */
    public static Gaps of(StepSeries.Window levels) {
        int[] count = {0};
        int[] flickers = {0};
        long[] total = {0};
        long[] longest = {0};
        long[] open = {0};   // length of the gap in progress
        levels.forEach((v, d) -> {
            if (v <= 0) {
                open[0] += d;
            } else if (open[0] > 0) {
                close(open[0], count, flickers, total, longest);
                open[0] = 0;
            }
        });
        if (open[0] > 0) {
            close(open[0], count, flickers, total, longest);
        }
        return new Gaps(count[0], total[0], longest[0], flickers[0]);
    }

    private static void close(long gap, int[] count, int[] flickers, long[] total, long[] longest) {
        longest[0] = Math.max(longest[0], gap);
        if (gap < FLICKER_NANOS) {
            flickers[0]++;
        } else {
            count[0]++;
            total[0] += gap;
        }
    }
}
