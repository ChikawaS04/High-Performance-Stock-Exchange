package soak;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TargetsTest {

    private static final long OPEN = 10_000_000L;
    private static final long S = 1_000_000_000L;

    private static PricePath.Summary price(long maxAbs) {
        return new PricePath.Summary(OPEN, OPEN + maxAbs, OPEN, OPEN, maxAbs, 0, 0, 0);
    }

    private static final Gaps NONE = new Gaps(0, 0, 0, 0);
    private static final LimitTime FREE = new LimitTime(1_000, 10, 100, 0, 0, 0);

    @Test
    void aCalmRunPassesEveryTarget() {
        Targets t = Targets.of(price(10), NONE, NONE, FREE, Map.of("TREND", FREE, "INST", FREE), 9, 10, 10);
        assertTrue(t.all());
    }

    @Test
    void tTwoAllowsExactlyTwoSecondsOnEitherSide() {
        Gaps two = new Gaps(1, 2 * S, 2 * S, 0);
        Gaps over = new Gaps(1, 2 * S + 1, 2 * S + 1, 0);
        assertTrue(Targets.of(price(0), two, NONE, FREE, Map.of(), 10, 10, 10).t2());
        assertFalse(Targets.of(price(0), NONE, over, FREE, Map.of(), 10, 10, 10).t2());
    }

    @Test
    void tThreeFailsOnAnyTimeAtTheMakersHardLimitButNotOnPinnedTime() {
        LimitTime pinnedOnly = new LimitTime(8_500, 100, 100, 0, 40, 60);
        LimitTime atLimit = new LimitTime(8_500, 100, 100, 1, 40, 60);
        assertTrue(Targets.of(price(0), NONE, NONE, pinnedOnly, Map.of(), 10, 10, 10).t3());
        assertFalse(Targets.of(price(0), NONE, NONE, atLimit, Map.of(), 10, 10, 10).t3());
    }

    @Test
    void tFourFailsWhenAnyOneTakerIsPinnedMoreThanTenPercent() {
        LimitTime pinned = new LimitTime(1_500, 50, 100, 70, 78, 80);
        assertFalse(Targets.of(price(0), NONE, NONE, FREE, Map.of("TREND", pinned, "INST", FREE), 10, 10, 10).t4());
    }

    @Test
    void tFiveIsEightyPercentOfTheMakersLevelsOnEachSideAndScalesWithTheLadder() {
        assertTrue(Targets.levelsMeet(8, 10));
        assertFalse(Targets.levelsMeet(7, 10));
        assertTrue(Targets.levelsMeet(36, 45));
        assertFalse(Targets.levelsMeet(35, 45));
        assertEquals(8.0, Targets.levelsThreshold(10));
        // The P22-0 book: bid median 6, ask 11.
        assertFalse(Targets.of(price(0), NONE, NONE, FREE, Map.of(), 6, 11, 10).t5());
    }
}
