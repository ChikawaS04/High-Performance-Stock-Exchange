package soak;

import model.Prices;

/**
 * Price metrics of one run (P22-1, D1 and review decision 4): drift from the open, high, low,
 * range, and the standard deviation of 1-minute returns. The price is the last trade; before the
 * first trade it is the open. Prices are long units of $0.0001 and every price metric is exact;
 * only the percentages and the return statistics are doubles, and they are reported, never traded.
 *
 * <p>Pure: fed trade prints with their venue timestamps, queried over a window.
 */
public final class PricePath {

    private final long open;
    private final StepSeries last;
    private long[] tradeTimes = new long[256];
    private long[] tradePrices = new long[256];
    private int trades;

    public PricePath(long openUnits) {
        if (openUnits <= 0) {
            throw new IllegalArgumentException("open must be positive: " + openUnits);
        }
        this.open = openUnits;
        this.last = new StepSeries(openUnits);
    }

    /** One trade print at venue time {@code t}. Non-positive prices are ignored. */
    public void onTrade(long t, long priceUnits) {
        if (priceUnits <= 0) {
            return;
        }
        last.set(t, priceUnits);
        if (trades == tradeTimes.length) {
            tradeTimes = java.util.Arrays.copyOf(tradeTimes, trades * 2);
            tradePrices = java.util.Arrays.copyOf(tradePrices, trades * 2);
        }
        tradeTimes[trades] = t;
        tradePrices[trades] = priceUnits;
        trades++;
    }

    public long open() {
        return open;
    }

    /** The last trade at or before {@code t}, the open before any. */
    public long priceAt(long t) {
        return last.valueAt(t);
    }

    /** Trade prints with a timestamp in {@code [start, end]}. */
    public long tradesBetween(long start, long end) {
        long c = 0;
        for (int i = 0; i < trades; i++) {
            if (tradeTimes[i] >= start && tradeTimes[i] <= end) c++;
        }
        return c;
    }

    /** The metrics over {@code [start, end]}; the price in force at the start counts. */
    public Summary summary(long start, long end, long minuteNanos) {
        long hi = priceAt(start);
        long lo = hi;
        for (int i = 0; i < trades; i++) {
            if (tradeTimes[i] < start || tradeTimes[i] > end) continue;
            hi = Math.max(hi, tradePrices[i]);
            lo = Math.min(lo, tradePrices[i]);
        }
        long endPx = priceAt(end);
        long maxAbs = Math.max(Math.abs(hi - open), Math.abs(lo - open));
        long minutes = (end - start) / minuteNanos;
        double[] returns = new double[(int) Math.max(0, minutes)];
        long prev = priceAt(start);
        for (int k = 1; k <= minutes; k++) {
            long p = priceAt(start + k * minuteNanos);
            returns[k - 1] = (double) (p - prev) / prev;
            prev = p;
        }
        return new Summary(open, hi, lo, endPx, maxAbs, endPx - open, stdDevBasisPoints(returns), returns.length);
    }

    /** Sample standard deviation (n − 1) in basis points; 0 below two returns. */
    static double stdDevBasisPoints(double[] r) {
        if (r.length < 2) {
            return 0;
        }
        double mean = 0;
        for (double x : r) mean += x;
        mean /= r.length;
        double ss = 0;
        for (double x : r) ss += (x - mean) * (x - mean);
        return Math.sqrt(ss / (r.length - 1)) * 10_000;
    }

    /**
     * @param maxAbsDriftUnits largest |price − open| in the window
     * @param endDriftUnits    signed end price − open
     */
    public record Summary(long open, long high, long low, long end, long maxAbsDriftUnits, long endDriftUnits,
                          double returnStdDevBp, int returnCount) {

        public long rangeUnits() {
            return high - low;
        }

        public static double ticks(long units) {
            return (double) units / Prices.TICK;
        }

        public double percentOfOpen(long units) {
            return 100.0 * units / open;
        }

        /** T1: every price in the window within ±2% of the open, exactly: |d| × 50 ≤ open. */
        public boolean withinTwoPercent() {
            return maxAbsDriftUnits * 50 <= open;
        }
    }
}
