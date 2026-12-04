package participant;

import model.Prices;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.ticks;

/** The maker's fair value (P22-2): the anchor and the last trade blended, the pull bounded. Pure. */
class MakerFairValueTest {

    @Test
    void anchorOnlyIsTheFullWeightWithABoundAtLeastTheDistance() {
        assertEquals(OPEN, MakerFairValue.of(OPEN, OPEN - ticks(37), 100, 1_000));
        assertEquals(OPEN, MakerFairValue.of(OPEN, OPEN + ticks(250), 100, 250));
    }

    @Test
    void lastTradeOnlyIsZeroWeightOrZeroBound() {
        long last = OPEN - ticks(80);
        assertEquals(last, MakerFairValue.of(OPEN, last, 0, 1_000));
        assertEquals(last, MakerFairValue.of(OPEN, last, 100, 0));
    }

    @Test
    void theBlendIsTheWeightOfTheDistanceTruncatedTowardThePrint() {
        assertEquals(OPEN - ticks(30), MakerFairValue.of(OPEN, OPEN - ticks(40), 25, 1_000));   // 40 below, 10 up
        assertEquals(OPEN + ticks(30), MakerFairValue.of(OPEN, OPEN + ticks(40), 25, 1_000));   // mirrored
        // 7 ticks away at 25% is 1.75 ticks: truncated to 1, toward the print, either way.
        assertEquals(OPEN - ticks(6), MakerFairValue.of(OPEN, OPEN - ticks(7), 25, 1_000));
        assertEquals(OPEN + ticks(6), MakerFairValue.of(OPEN, OPEN + ticks(7), 25, 1_000));
        assertEquals(OPEN - ticks(3), MakerFairValue.of(OPEN, OPEN - ticks(3), 25, 1_000), "under one tick of pull: none");
    }

    @Test
    void theBoundClampsBothWays() {
        assertEquals(OPEN - ticks(400) + ticks(5), MakerFairValue.of(OPEN, OPEN - ticks(400), 25, 5));
        assertEquals(OPEN + ticks(400) - ticks(5), MakerFairValue.of(OPEN, OPEN + ticks(400), 25, 5));
        assertEquals(5, MakerFairValue.pullTicks(OPEN, OPEN - ticks(400), 25, 5));
        assertEquals(-5, MakerFairValue.pullTicks(OPEN, OPEN + ticks(400), 25, 5));
        assertEquals(0, MakerFairValue.pullTicks(OPEN, OPEN, 25, 5), "at the anchor: no pull");
    }

    @Test
    void theResultIsAlwaysOnTheTick() {
        for (int d = -300; d <= 300; d += 7) {
            for (int w = 0; w <= 100; w += 5) {
                long fv = MakerFairValue.of(OPEN, OPEN + ticks(d), w, 50);
                assertTrue(Prices.isOnTick(fv), "distance " + d + " weight " + w);
            }
        }
    }

    @Test
    void badSettingsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> MakerFairValue.of(OPEN, OPEN, 101, 5));
        assertThrows(IllegalArgumentException.class, () -> MakerFairValue.of(OPEN, OPEN, -1, 5));
        assertThrows(IllegalArgumentException.class, () -> MakerFairValue.of(OPEN, OPEN, 25, -1));
    }
}
