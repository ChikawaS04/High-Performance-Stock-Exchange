package participant;

import model.Side;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P22-3 (D4): the taker leans, pure. */
class PositionLeanTest {

    private static final long LIMIT = 10_000;

    @Test
    void noLeanAtOrBelowTheStart() {
        for (long pos = 0; pos <= 5_000; pos += 250) {
            assertEquals(0, PositionLean.weightPerMille(pos, LIMIT, 50, 100), "at " + pos);
            assertEquals(0, PositionLean.weightPerMille(-pos, LIMIT, 50, 100), "at " + -pos);
            assertEquals(50, PositionLean.instReducePct(pos, LIMIT, 50, 95), "inst at " + pos);
            assertEquals(0, PositionLean.trendReducePerMille(pos, LIMIT, 50), "trend at " + pos);
        }
    }

    @Test
    void theWeightRisesLinearlyToFullAndStaysThere() {
        assertEquals(500, PositionLean.weightPerMille(7_500, LIMIT, 50, 100));
        assertEquals(1_000, PositionLean.weightPerMille(10_000, LIMIT, 50, 100));
        assertEquals(1_000, PositionLean.weightPerMille(12_000, LIMIT, 50, 100), "past the limit stays full");
        long previous = -1;
        for (long pos = 0; pos <= 11_000; pos += 100) {
            long w = PositionLean.weightPerMille(pos, LIMIT, 50, 100);
            assertTrue(w >= previous, "monotonic at " + pos);
            assertTrue(w >= 0 && w <= 1_000);
            previous = w;
        }
    }

    @Test
    void aStartOfOneHundredIsOff() {
        assertEquals(0, PositionLean.weightPerMille(LIMIT, LIMIT, PositionLean.OFF, 100));
        assertEquals(50, PositionLean.instReducePct(LIMIT, LIMIT, PositionLean.OFF, 95));
    }

    @Test
    void instReducesAlmostAlwaysBySixtyPercentOfTheLimit() {
        assertEquals(50, PositionLean.instReducePct(5_000, LIMIT, 50, 95));
        assertEquals(72, PositionLean.instReducePct(5_500, LIMIT, 50, 95), "halfway up the ramp");
        assertEquals(95, PositionLean.instReducePct(6_000, LIMIT, 50, 95));
        assertEquals(95, PositionLean.instReducePct(9_900, LIMIT, 50, 95));
        assertEquals(100, PositionLean.instReducePct(8_000, LIMIT, 50, 100));
        assertThrows(IllegalArgumentException.class, () -> PositionLean.instReducePct(0, LIMIT, 50, 49));
    }

    @Test
    void trendIsCertainToReduceAtItsLimit() {
        assertEquals(0, PositionLean.trendReducePerMille(750, 1_500, 50));
        assertEquals(500, PositionLean.trendReducePerMille(1_125, 1_500, 50));
        assertEquals(1_000, PositionLean.trendReducePerMille(1_500, 1_500, 50));
    }

    @Test
    void everyLeanIsSymmetricForLongAndShort() {
        for (long pos = 0; pos <= 11_000; pos += 137) {
            assertEquals(PositionLean.weightPerMille(pos, LIMIT, 50, 100),
                    PositionLean.weightPerMille(-pos, LIMIT, 50, 100));
            assertEquals(PositionLean.instReducePct(pos, LIMIT, 50, 95),
                    PositionLean.instReducePct(-pos, LIMIT, 50, 95));
            assertEquals(PositionLean.campaignCap(Side.BUY, pos, LIMIT, 200),
                    PositionLean.campaignCap(Side.SELL, -pos, LIMIT, 200));
            assertEquals(PositionLean.campaignCap(Side.SELL, pos, LIMIT, 200),
                    PositionLean.campaignCap(Side.BUY, -pos, LIMIT, 200));
        }
    }

    @Test
    void theReducingSideFlattens() {
        assertEquals(Side.SELL, PositionLean.reducingSide(1));
        assertEquals(Side.BUY, PositionLean.reducingSide(-1));
        assertNull(PositionLean.reducingSide(0));
        assertTrue(PositionLean.adds(Side.BUY, 0) && PositionLean.adds(Side.SELL, 0), "from flat either side adds");
        assertTrue(PositionLean.adds(Side.BUY, 10) && !PositionLean.adds(Side.SELL, 10));
    }

    @Test
    void aCampaignNeverTakesThePositionPastTheLimitLessItsMargin() {
        for (long pos = -9_800; pos <= 9_800; pos += 100) {
            for (Side side : Side.values()) {
                long cap = PositionLean.campaignCap(side, pos, LIMIT, 200);
                long end = pos + (side == Side.BUY ? cap : -cap);
                assertTrue(Math.abs(end) <= LIMIT - 200, side + " from " + pos + " ends at " + end);
            }
        }
        assertEquals(9_800, PositionLean.campaignCap(Side.BUY, 0, LIMIT, 200));
        assertEquals(1_800, PositionLean.campaignCap(Side.SELL, -8_000, LIMIT, 200));
        assertEquals(17_800, PositionLean.campaignCap(Side.BUY, -8_000, LIMIT, 200), "reducing: room to the far side");
        assertEquals(0, PositionLean.campaignCap(Side.SELL, -9_900, LIMIT, 200), "never negative");
    }

    @Test
    void badArgumentsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> PositionLean.weightPerMille(0, 0, 50, 100));
        assertThrows(IllegalArgumentException.class, () -> PositionLean.weightPerMille(0, LIMIT, 0, 100));
        assertThrows(IllegalArgumentException.class, () -> PositionLean.weightPerMille(0, LIMIT, 60, 50));
    }
}
