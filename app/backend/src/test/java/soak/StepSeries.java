package soak;

import java.util.Arrays;
import java.util.function.LongPredicate;

/**
 * A step function of time (P22-1): a value that holds from one change to the next, as the book
 * does between two BOOK frames (one frame per inbound command, nothing in between). Times are
 * epoch nanoseconds on the venue's clock. Pure: no clock, no I/O.
 *
 * <p>Changes are recorded with {@link #set}; {@link #window} then clips the function to
 * {@code [start, end)}. Before the first change the value is {@code initial}. A change at or
 * before the window start sets the value the window opens with; a change at or after its end is
 * ignored by every query.
 */
public final class StepSeries {

    private long[] times = new long[256];
    private long[] values = new long[256];
    private int n;
    private final long initial;

    public StepSeries(long initial) {
        this.initial = initial;
    }

    /** The value becomes {@code value} at time {@code t}. Times must not go backwards. */
    public void set(long t, long value) {
        if (n > 0 && t < times[n - 1]) {
            throw new IllegalArgumentException("time went backwards: " + t + " after " + times[n - 1]);
        }
        if (n > 0 && times[n - 1] == t) {
            values[n - 1] = value;   // last write at one instant wins
            return;
        }
        if (n == times.length) {
            times = Arrays.copyOf(times, n * 2);
            values = Arrays.copyOf(values, n * 2);
        }
        times[n] = t;
        values[n] = value;
        n++;
    }

    /** The value in force at time {@code t} (the last change at or before it). */
    public long valueAt(long t) {
        int i = Arrays.binarySearch(times, 0, n, t);
        if (i >= 0) {
            while (i + 1 < n && times[i + 1] == t) i++;
            return values[i];
        }
        int before = -i - 2;
        return before < 0 ? initial : values[before];
    }

    /** The function clipped to {@code [start, end)}, for the duration queries. */
    public Window window(long start, long end) {
        if (end < start) {
            throw new IllegalArgumentException("end " + end + " is before start " + start);
        }
        return new Window(start, end);
    }

    /** Segments of the clipped function: each value with how long it held. */
    public final class Window {
        private final long start;
        private final long end;

        private Window(long start, long end) {
            this.start = start;
            this.end = end;
        }

        public long durationNanos() {
            return end - start;
        }

        /** Total time the value satisfied {@code p}. */
        public long timeWhere(LongPredicate p) {
            long[] total = {0};
            forEach((v, d) -> {
                if (p.test(v)) total[0] += d;
            });
            return total[0];
        }

        /**
         * Time-weighted percentile, {@code q} in [0, 1]: the smallest value v such that the value
         * was at or below v for at least {@code q} of the window. An empty window gives the value
         * at its start.
         */
        public long percentile(double q) {
            if (q < 0 || q > 1) {
                throw new IllegalArgumentException("q must be in [0, 1]: " + q);
            }
            if (end == start) {
                return valueAt(start);
            }
            java.util.List<long[]> pieces = new java.util.ArrayList<>();
            forEach((v, d) -> pieces.add(new long[] {v, d}));
            long[][] s = pieces.toArray(new long[0][]);
            Arrays.sort(s, (a, b) -> Long.compare(a[0], b[0]));
            long total = end - start;
            long acc = 0;
            for (long[] e : s) {
                acc += e[1];
                if ((double) acc >= q * total) {
                    return e[0];
                }
            }
            return s[s.length - 1][0];
        }

        /** Each (value, duration) piece of the window, in time order, zero-length pieces skipped. */
        public void forEach(Segment visitor) {
            long cursor = start;
            long value = valueAt(start);
            int i = Arrays.binarySearch(times, 0, n, start);
            int next = i >= 0 ? i + 1 : -i - 1;
            while (next < n && times[next] <= start) next++;
            for (; next < n && times[next] < end; next++) {
                long d = times[next] - cursor;
                if (d > 0) visitor.accept(value, d);
                cursor = times[next];
                value = values[next];
            }
            long d = end - cursor;
            if (d > 0) visitor.accept(value, d);
        }
    }

    @FunctionalInterface
    public interface Segment {
        void accept(long value, long durationNanos);
    }
}
