package soak;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PricePathTest {

    private static final long OPEN = 10_000_000L;   // $1000.00
    private static final long TICK = 100L;
    private static final long MIN = 60_000_000_000L;

    @Test
    void beforeTheFirstTradeThePriceIsTheOpen() {
        PricePath p = new PricePath(OPEN);
        PricePath.Summary s = p.summary(0, 5 * MIN, MIN);
        assertEquals(OPEN, s.end());
        assertEquals(0, s.maxAbsDriftUnits());
        assertEquals(0, s.rangeUnits());
        assertEquals(0.0, s.returnStdDevBp());
        assertEquals(5, s.returnCount());
    }

    @Test
    void driftAndRangeAreExactInTicksAndPercent() {
        PricePath p = new PricePath(OPEN);
        p.onTrade(MIN / 2, OPEN + 30 * TICK);
        p.onTrade(MIN, OPEN - 92 * TICK);
        p.onTrade(2 * MIN, OPEN - 50 * TICK);
        PricePath.Summary s = p.summary(0, 3 * MIN, MIN);
        assertEquals(OPEN + 30 * TICK, s.high());
        assertEquals(OPEN - 92 * TICK, s.low());
        assertEquals(92 * TICK, s.maxAbsDriftUnits());
        assertEquals(-50 * TICK, s.endDriftUnits());
        assertEquals(122.0, PricePath.Summary.ticks(s.rangeUnits()));
        // 50 ticks of $0.01 on $1000.00 is 0.05%; 122 ticks is 0.122%.
        assertEquals(-0.05, s.percentOfOpen(s.endDriftUnits()), 1e-12);
        assertEquals(0.122, s.percentOfOpen(s.rangeUnits()), 1e-12);
    }

    @Test
    void tradesOutsideTheWindowDoNotMoveHighOrLowButThePriceInForceAtTheStartCounts() {
        PricePath p = new PricePath(OPEN);
        p.onTrade(10, OPEN + 500 * TICK);       // before the window, still in force at its start
        p.onTrade(MIN + 100, OPEN - 10 * TICK);
        p.onTrade(10 * MIN, OPEN - 900 * TICK);  // after the window
        PricePath.Summary s = p.summary(MIN, 2 * MIN, MIN);
        assertEquals(OPEN + 500 * TICK, s.high());
        assertEquals(OPEN - 10 * TICK, s.low());
        assertEquals(1, p.tradesBetween(MIN, 2 * MIN));
    }

    @Test
    void returnStdDevIsTheSampleStandardDeviationOfOneMinuteReturnsInBasisPoints() {
        // Returns of +1% and −1%: mean 0, sample sd sqrt((1e-4 + 1e-4) / 1) = 0.014142 = 141.42 bp.
        assertEquals(141.4213562, PricePath.stdDevBasisPoints(new double[] {0.01, -0.01}), 1e-6);
        assertEquals(0.0, PricePath.stdDevBasisPoints(new double[] {0.01}));
        PricePath p = new PricePath(OPEN);
        p.onTrade(MIN, OPEN + OPEN / 100);        // +1% at the first boundary
        p.onTrade(2 * MIN, OPEN + OPEN / 100);    // flat
        PricePath.Summary s = p.summary(0, 2 * MIN, MIN);
        assertEquals(2, s.returnCount());
        // returns 0.01 and 0: sd = sqrt(((0.005)^2 * 2) / 1) = 0.0070711
        assertEquals(70.7106781, s.returnStdDevBp(), 1e-6);
    }

    @Test
    void tOneAllowsExactlyTwoPercentAndNotOneTickMore() {
        PricePath p = new PricePath(OPEN);
        p.onTrade(1, OPEN - OPEN / 50);
        assertTrue(p.summary(0, MIN, MIN).withinTwoPercent());
        p.onTrade(2, OPEN + OPEN / 50 + TICK);
        assertFalse(p.summary(0, MIN, MIN).withinTwoPercent());
    }

    @Test
    void aNonPositiveOpenIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new PricePath(0));
    }
}
