package participant;

import model.Prices;
import model.Side;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.ticks;

/** P22-3 (D4): the revert bot's fair value, strength, hold cap and time stop, pure. */
class RevertSignalTest {

    private static final long LIMIT = 2_000;
    private static final long HOLD = 1_600;

    @Test
    void fairValueIsTheOpenAtWeightZeroAndTheEmaAtOneHundred() {
        double ema = OPEN - ticks(40);
        assertEquals(OPEN, RevertSignal.fairValue(OPEN, ema, 0));
        assertEquals(ema, RevertSignal.fairValue(OPEN, ema, 100));
        assertEquals(OPEN - ticks(10), RevertSignal.fairValue(OPEN, ema, 25), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> RevertSignal.fairValue(OPEN, ema, 101));
    }

    @Test
    void deviationIsSignedInTicks() {
        assertEquals(-12.0, RevertSignal.deviationTicks(OPEN - ticks(12), OPEN), 1e-9);
        assertEquals(12.0, RevertSignal.deviationTicks(OPEN + ticks(12), OPEN), 1e-9);
        assertEquals(0.5, RevertSignal.deviationTicks(OPEN + Prices.TICK / 2, OPEN), 1e-9);
    }

    @Test
    void strengthGrowsWithDistanceAndIsCapped() {
        assertEquals(0, RevertSignal.fadeQty(5.9, 6, 100, 400), "inside the entry: nothing");
        assertEquals(100, RevertSignal.fadeQty(6, 6, 100, 400));
        assertEquals(300, RevertSignal.fadeQty(19, 6, 100, 400));
        assertEquals(400, RevertSignal.fadeQty(500, 6, 100, 400), "capped");
        long previous = 0;
        for (double dev = 0; dev <= 60; dev += 0.5) {
            long q = RevertSignal.fadeQty(dev, 6, 100, 400);
            assertTrue(q >= previous, "non-decreasing at " + dev);
            assertEquals(q, RevertSignal.fadeQty(-dev, 6, 100, 400), "symmetric at " + dev);
            previous = q;
        }
    }

    @Test
    void theHoldCapNeverTakesThePositionPastTheHoldLevel() {
        assertEquals(HOLD, RevertSignal.holdLevel(LIMIT, 80));
        for (long pos = -HOLD; pos <= HOLD; pos += 10) {
            for (long working = 0; working <= 400; working += 100) {
                for (Side side : Side.values()) {
                    long q = RevertSignal.capToHold(400, side, pos, HOLD, working);
                    long end = pos + (side == Side.BUY ? q + working : -(q + working));
                    assertTrue(q == 0 || Math.abs(end) <= HOLD, side + " from " + pos + " working " + working);
                    assertEquals(0, q % RevertSignal.LOT, "whole lots");
                    assertEquals(q, RevertSignal.capToHold(400, OwnOrders.opposite(side), -pos, HOLD, working),
                            "symmetric");
                }
            }
        }
        assertEquals(0, RevertSignal.capToHold(400, Side.BUY, 1_510, HOLD, 0), "less than a lot of room: nothing");
        assertEquals(400, RevertSignal.capToHold(400, Side.SELL, 1_510, HOLD, 0), "a reducing fade is not cut");
    }

    @Test
    void atTheHoldLevelTheAddingSideGetsNothing() {
        // A2: at the hold (which is where the time stop starts) a fade or take on the adding side is 0.
        for (long pos = HOLD - RevertSignal.LOT + 1; pos <= LIMIT; pos += 7) {
            assertTrue(RevertSignal.atHold(pos, HOLD));
            assertEquals(0, RevertSignal.capToHold(400, Side.BUY, pos, HOLD, 0), "long " + pos);
            assertEquals(0, RevertSignal.capToHold(400, Side.SELL, -pos, HOLD, 0), "short " + pos);
        }
        assertFalse(RevertSignal.atHold(HOLD - RevertSignal.LOT, HOLD));
    }

    @Test
    void theTimeStopStartsAfterTheHoldTimeAndRunsToHalfTheLimit() {
        long since = RevertSignal.heldSince(RevertSignal.NOT_HELD, 1_600, HOLD, 1_000);
        assertEquals(1_000, since);
        assertEquals(1_000, RevertSignal.heldSince(since, 1_550, HOLD, 50_000), "still at the hold");
        assertEquals(RevertSignal.NOT_HELD, RevertSignal.heldSince(since, 1_400, HOLD, 60_000), "left the hold");

        assertFalse(RevertSignal.exiting(false, 1_600, LIMIT, 80, since, 120_999, 120_000));
        assertTrue(RevertSignal.exiting(false, 1_600, LIMIT, 80, since, 121_000, 120_000));
        assertTrue(RevertSignal.exiting(true, 1_200, LIMIT, 80, RevertSignal.NOT_HELD, 200_000, 120_000),
                "stays in EXIT below the hold");
        assertFalse(RevertSignal.exiting(true, 1_000, LIMIT, 80, RevertSignal.NOT_HELD, 200_000, 120_000),
                "leaves EXIT at half the limit");
        assertFalse(RevertSignal.exiting(false, 1_600, LIMIT, 80, RevertSignal.NOT_HELD, 500_000, 120_000),
                "never held: no stop");
        assertFalse(RevertSignal.exiting(false, 2_000, LIMIT, 100, 0, 500_000, 1), "hold 100 is off");
    }

    @Test
    void theTimeStopIsSymmetric() {
        for (long pos = 0; pos <= LIMIT; pos += 50) {
            assertEquals(RevertSignal.heldSince(RevertSignal.NOT_HELD, pos, HOLD, 7),
                    RevertSignal.heldSince(RevertSignal.NOT_HELD, -pos, HOLD, 7));
            assertEquals(RevertSignal.exiting(true, pos, LIMIT, 80, 0, 10, 5),
                    RevertSignal.exiting(true, -pos, LIMIT, 80, 0, 10, 5));
            assertEquals(RevertSignal.exitQty(pos, LIMIT, 400), RevertSignal.exitQty(-pos, LIMIT, 400));
        }
    }

    @Test
    void theExitNeverGoesBelowHalfTheLimit() {
        assertEquals(400, RevertSignal.exitQty(1_600, LIMIT, 400));
        assertEquals(150, RevertSignal.exitQty(1_150, LIMIT, 400));
        assertEquals(0, RevertSignal.exitQty(1_000, LIMIT, 400));
        assertEquals(0, RevertSignal.exitQty(200, LIMIT, 400));
    }
}
