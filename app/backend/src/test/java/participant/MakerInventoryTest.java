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
        // P22-6: nearest-lot rounding. Rounded down these were 2,600 and 1,200.
        assertEquals(3_000, sum(side(Side.BUY, 5_100)));
        assertEquals(1_400, sum(side(Side.BUY, 7_000)));
        assertEquals(1_000, sum(side(Side.BUY, 8_000)));
        assertEquals(0, MakerInventory.addingSidePct(MAX, MAX, SOFT, SKEW), "at the hard limit");
        assertEquals(0, MakerInventory.addingSidePct(MAX * 2, MAX, SOFT, SKEW), "past it: clamped");
    }

    /** P22-6: each level goes to the nearest whole lot, a half lot rounding up, never below one lot. */
    @Test
    void levelsRoundToTheNearestLot() {
        assertEquals(300, MakerInventory.levelQty(300, 84), "252 -> 300");
        assertEquals(200, MakerInventory.levelQty(300, 83), "249 -> 200");
        assertEquals(200, MakerInventory.levelQty(300, 50), "150, a half lot, rounds up");
        assertEquals(100, MakerInventory.levelQty(300, 49), "147 -> 100");
        assertEquals(300, MakerInventory.levelQty(500, 50), "250 -> 300");
        assertEquals(100, MakerInventory.levelQty(100, 1), "never below one lot");
        assertEquals(100, MakerInventory.levelQty(1_000, 0));
        assertEquals(1_000, MakerInventory.levelQty(1_000, 96), "960 -> 1,000");
    }

    private static final long DEEP_MAX = 17_000;
    private static final int DEEP_SOFT = 30;
    private static final long[] DEEP = MarketMakerStrategy.Config.levelQtys(45, 300);

    private static long[] deep(long position) {
        return MakerInventory.ladder(DEEP, MakerInventory.sidePct(Side.BUY, position, DEEP_MAX, DEEP_SOFT, SKEW));
    }

    /**
     * P22-6 production ladder (45 levels, 100 / 200 / 300 then 300, limit 17,000, soft 30%): the adding
     * side keeps its full size near flat and changes at only three positions. Rounded down it changed at
     * 102 (to 8,800) and 3,468 (to 4,500), so it re-sized all 43 outer levels at every zero crossing.
     */
    @Test
    void theDeepLadderHasADeadZoneNearFlatAndThreeSteps() {
        assertEquals(13_200, sum(DEEP));
        for (long p = 0; p < 1_734; p++) {
            assertArrayEquals(DEEP, deep(p), "full size at " + p);
        }
        assertEquals(8_900, sum(deep(1_734)), "the outer levels go to 200");
        assertEquals(8_900, sum(deep(2_651)));
        assertEquals(8_800, sum(deep(2_652)), "level 2 goes to 100");
        assertEquals(8_800, sum(deep(5_337)));
        assertEquals(4_500, sum(deep(5_338)), "every level one lot");
        assertEquals(4_500, sum(deep(DEEP_MAX)));
        long changes = 0;
        long[] prev = deep(0);
        for (long p = 1; p <= DEEP_MAX; p++) {
            long[] q = deep(p);
            if (!java.util.Arrays.equals(q, prev)) changes++;
            prev = q;
        }
        assertEquals(3, changes);
    }

    /** P22-6: under the gate's working-as-filled rule, the whole adding side rests up to 12,500 shares. */
    @Test
    void theWholeDeepAddingSideFitsTheLimitUpToTwelveAndAHalfThousand() {
        RiskLimits risk = new RiskLimits(10_000_000L, RiskLimits.DEFAULT_BAND_PERCENT, DEEP_MAX);
        for (long p = 0; p <= 12_500; p += 100) {
            long working = 0;
            for (long q : deep(p)) {
                assertTrue(risk.allows(Side.BUY, q, p, working), "level at position " + p);
                working += q;
            }
        }
        long working = 0;
        int levels = 0;
        for (long q : deep(12_600)) {
            if (!risk.allows(Side.BUY, q, 12_600, working)) break;
            working += q;
            levels++;
        }
        assertEquals(44, levels, "past 12,500 the outermost level drops first");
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
