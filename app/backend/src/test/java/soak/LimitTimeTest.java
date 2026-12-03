package soak;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LimitTimeTest {

    @Test
    void revertStuckAt1910Of2000IsPinnedButNeverAtTheHardLimit() {
        // The P22-0 case: its smallest fade (100) would take 1,910 past 2,000.
        StepSeries pos = new StepSeries(0);
        pos.set(10, 1_910);
        LimitTime lt = LimitTime.of(pos.window(0, 100), 2_000, 100);
        assertEquals(0, lt.atLimitNanos());
        assertEquals(90, lt.pinnedNanos());
        assertEquals(90, lt.aboveHalfNanos());
        assertEquals(0.9, lt.pinnedFraction(), 1e-12);
    }

    @Test
    void exactlyLimitMinusTheMinimumOrderIsNotPinned() {
        StepSeries pos = new StepSeries(0);
        pos.set(0, -1_900);   // one more 100 lands exactly on 2,000, which the gate allows
        LimitTime lt = LimitTime.of(pos.window(0, 100), 2_000, 100);
        assertEquals(0, lt.pinnedNanos());
        pos.set(50, -1_901);
        assertEquals(50, LimitTime.of(pos.window(0, 100), 2_000, 100).pinnedNanos());
    }

    @Test
    void theHardLimitCountsBothSignsAndIsAlsoPinned() {
        StepSeries pos = new StepSeries(0);
        pos.set(0, 1_500);
        pos.set(40, -1_500);
        pos.set(70, 0);
        LimitTime lt = LimitTime.of(pos.window(0, 100), 1_500, 50);
        assertEquals(70, lt.atLimitNanos());
        assertEquals(70, lt.pinnedNanos());
    }

    @Test
    void aboveHalfIsStrictlyAboveHalf() {
        StepSeries pos = new StepSeries(0);
        pos.set(0, 500);     // exactly half of 1,000: not above
        pos.set(50, -501);
        assertEquals(50, LimitTime.of(pos.window(0, 100), 1_000, 10).aboveHalfNanos());
    }

    @Test
    void tFourAllowsExactlyTenPercentPinned() {
        assertTrue(new LimitTime(100, 1, 1_000, 0, 100, 0).pinnedAtMostTenPercent());
        assertFalse(new LimitTime(100, 1, 1_000, 0, 101, 0).pinnedAtMostTenPercent());
    }

    @Test
    void aNonPositiveLimitOrMinimumIsRefused() {
        StepSeries pos = new StepSeries(0);
        assertThrows(IllegalArgumentException.class, () -> LimitTime.of(pos.window(0, 1), 0, 1));
        assertThrows(IllegalArgumentException.class, () -> LimitTime.of(pos.window(0, 1), 10, 0));
    }
}
