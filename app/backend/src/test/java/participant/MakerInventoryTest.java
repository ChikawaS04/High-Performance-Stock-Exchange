package participant;

import model.Side;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The maker's inventory controls (P22-2): price skew and size asymmetry. Pure. */
class MakerInventoryTest {

    private static final long MAX = 8_500;
    private static final int SOFT = 60;
    private static final int SKEW = 50;
    private static final long[] LADDER = MarketMakerStrategy.Config.levelQtys(10);

    private static long[] side(Side side, long position) {
        return MakerInventory.ladder(LADDER, MakerInventory.sidePct(side, position, MAX, SOFT, SKEW));
    }

    private static long sum(long[] q) {
        long s = 0;
        for (long x : q) s += x;
        return s;
    }

    @Test
    void flatHasNoSkewAndFullSizeBothSides() {
        assertEquals(0, MakerInventory.skewTicks(0, 600, 5));
        assertArrayEquals(LADDER, side(Side.BUY, 0));
        assertArrayEquals(LADDER, side(Side.SELL, 0));
    }

    @Test
    void longSkewsDownAndShrinksTheBidOnly() {
        assertEquals(5, MakerInventory.skewTicks(3_000, 600, 5), "positive skew: the centre moves down");
        assertEquals(3, MakerInventory.skewTicks(1_900, 600, 5));
        long[] bid = side(Side.BUY, 3_000);
        assertTrue(sum(bid) < sum(LADDER), "the side that adds inventory shrinks");
        assertArrayEquals(LADDER, side(Side.SELL, 3_000), "the reducing side keeps its full size");
    }

    @Test
    void shortMirrorsLong() {
        assertEquals(-5, MakerInventory.skewTicks(-3_000, 600, 5));
        assertArrayEquals(side(Side.BUY, 3_000), side(Side.SELL, -3_000));
        assertArrayEquals(LADDER, side(Side.BUY, -3_000));
    }

    @Test
    void theSizesAtThePlannedPositions() {
        assertEquals(100, MakerInventory.addingSidePct(0, MAX, SOFT, SKEW));
        assertEquals(50, MakerInventory.addingSidePct(5_100, MAX, SOFT, SKEW), "exactly the soft limit");
        assertEquals(2_600, sum(side(Side.BUY, 5_100)));
        assertEquals(1_200, sum(side(Side.BUY, 7_000)));
        assertEquals(1_000, sum(side(Side.BUY, 8_000)));
        assertEquals(0, MakerInventory.addingSidePct(MAX, MAX, SOFT, SKEW), "at the hard limit");
        assertEquals(0, MakerInventory.addingSidePct(MAX * 2, MAX, SOFT, SKEW), "past it: clamped");
    }

    @Test
    void theShrinkIsSteeperAboveTheSoftLimit() {
        // 1,000 shares below the soft limit against 1,000 above it.
        int belowDrop = MakerInventory.addingSidePct(4_100, MAX, SOFT, SKEW) - MakerInventory.addingSidePct(5_100, MAX, SOFT, SKEW);
        int aboveDrop = MakerInventory.addingSidePct(5_100, MAX, SOFT, SKEW) - MakerInventory.addingSidePct(6_100, MAX, SOFT, SKEW);
        assertTrue(aboveDrop > belowDrop, "above " + aboveDrop + " against below " + belowDrop);
    }

    @Test
    void neverBelowOneLotAndTheReducingSideAlwaysFull() {
        for (long p = -MAX; p <= MAX; p += 250) {
            for (Side s : Side.values()) {
                long[] q = side(s, p);
                for (long x : q) {
                    assertTrue(x >= MakerInventory.LOT, "position " + p + " " + s);
                    assertEquals(0, x % MakerInventory.LOT, "whole lots");
                }
                boolean reducing = (s == Side.BUY) ? p < 0 : p > 0;
                if (reducing || p == 0) {
                    assertArrayEquals(LADDER, q, "position " + p + " " + s);
                }
            }
        }
    }

    @Test
    void symmetricForLongAndShort() {
        for (long p = 0; p <= 2 * MAX; p += 137) {
            assertEquals(-MakerInventory.skewTicks(p, 600, 5), MakerInventory.skewTicks(-p, 600, 5));
            assertEquals(MakerInventory.addingSidePct(p, MAX, SOFT, SKEW), MakerInventory.addingSidePct(-p, MAX, SOFT, SKEW));
            assertArrayEquals(side(Side.BUY, p), side(Side.SELL, -p));
            assertArrayEquals(side(Side.SELL, p), side(Side.BUY, -p));
        }
    }

    @Test
    void theShrinkNeverGrowsTheSideAsThePositionGrows() {
        int prev = 101;
        for (long p = 0; p <= MAX; p += 50) {
            int pct = MakerInventory.addingSidePct(p, MAX, SOFT, SKEW);
            assertTrue(pct <= prev, "at " + p);
            prev = pct;
        }
    }

    @Test
    void aSoftLimitOfOneHundredTurnsTheSizeSkewOff() {
        assertEquals(100, MakerInventory.addingSidePct(8_000, MAX, 100, SKEW));
        assertEquals(100, MakerInventory.addingSidePct(MAX, MAX, 100, 100));
    }

    @Test
    void theSkewClipOffMeansNoPriceSkew() {
        assertEquals(0, MakerInventory.skewTicks(5_000, 0, 5));
    }

    @Test
    void badSettingsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> MakerInventory.addingSidePct(0, 0, SOFT, SKEW));
        assertThrows(IllegalArgumentException.class, () -> MakerInventory.addingSidePct(0, MAX, 0, SKEW));
        assertThrows(IllegalArgumentException.class, () -> MakerInventory.addingSidePct(0, MAX, 101, SKEW));
        assertThrows(IllegalArgumentException.class, () -> MakerInventory.addingSidePct(0, MAX, SOFT, 101));
    }
}
