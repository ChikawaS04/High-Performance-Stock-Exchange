package soak;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GapsTest {

    private static final long MS = 1_000_000L;

    @Test
    void aSideNeverEmptyHasNoGaps() {
        StepSeries levels = new StepSeries(0);
        levels.set(0, 5);
        assertEquals(new Gaps(0, 0, 0, 0), Gaps.of(levels.window(0, 1_000 * MS)));
    }

    @Test
    void gapsUnderFiftyMillisecondsAreFlickersNotJudgedGaps() {
        StepSeries levels = new StepSeries(0);
        levels.set(0, 5);
        levels.set(100 * MS, 0);
        levels.set(111 * MS, 5);      // 11 ms: a flicker
        levels.set(200 * MS, 0);
        levels.set(250 * MS, 5);      // exactly 50 ms: a gap
        levels.set(300 * MS, 0);
        levels.set(2_800 * MS, 5);    // 2.5 s
        Gaps g = Gaps.of(levels.window(0, 3_000 * MS));
        assertEquals(1, g.flickers());
        assertEquals(2, g.count());
        assertEquals(2_550 * MS, g.totalNanos());
        assertEquals(2_500 * MS, g.longestNanos());
    }

    @Test
    void consecutiveEmptyFramesAreOneGap() {
        StepSeries levels = new StepSeries(0);
        levels.set(0, 3);
        levels.set(100 * MS, 0);
        levels.set(200 * MS, 0);
        levels.set(300 * MS, 0);
        levels.set(400 * MS, 2);
        Gaps g = Gaps.of(levels.window(0, 500 * MS));
        assertEquals(1, g.count());
        assertEquals(300 * MS, g.longestNanos());
    }

    @Test
    void aGapOpenAtEitherEdgeIsCutAtTheWindow() {
        StepSeries levels = new StepSeries(0);   // empty before the first frame
        levels.set(100 * MS, 4);
        levels.set(900 * MS, 0);
        Gaps g = Gaps.of(levels.window(40 * MS, 1_000 * MS));
        assertEquals(2, g.count());
        assertEquals(60 * MS + 100 * MS, g.totalNanos());
        assertEquals(100 * MS, g.longestNanos());
    }
}
