package soak;

import org.junit.jupiter.api.Test;
import participant.Bots;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RestingByOwnerTest {

    private static final long MAKER_1 = Bots.Owner.MAKER.base() + 1;
    private static final long MAKER_2 = Bots.Owner.MAKER.base() + 2;
    private static final long NOISE_1 = Bots.Owner.NOISE.base() + 1;
    private static final long TREND_1 = Bots.Owner.TREND.base() + 1;

    @Test
    void acceptedOrdersRestUntilCancelledOrFilled() {
        RestingByOwner r = new RestingByOwner();
        r.onAccepted(1, MAKER_1, 300);
        r.onAccepted(2, MAKER_2, 100);
        r.onAccepted(3, NOISE_1, 100);
        assertEquals(400, r.resting(Bots.Owner.MAKER));
        assertEquals(500, r.total());
        r.onGone(4, MAKER_2);
        assertEquals(300, r.resting(Bots.Owner.MAKER));
        assertEquals(400, r.total());
    }

    @Test
    void aPassiveFillTakesItsQuantityOffAndAFullFillRemovesTheOrder() {
        RestingByOwner r = new RestingByOwner();
        r.onAccepted(1, MAKER_1, 300);
        r.onFill(2, TREND_1, 0, MAKER_1, 50);    // an IOC aggressor never accepted: not tracked
        assertEquals(250, r.resting(Bots.Owner.MAKER));
        assertEquals(0, r.resting(Bots.Owner.TREND));
        r.onFill(3, TREND_1, 0, MAKER_1, 250);
        assertEquals(0, r.total());
    }

    @Test
    void theMakerShareIsInPartsPerThousandAndMinusOneWhileNothingRests() {
        RestingByOwner r = new RestingByOwner();
        assertEquals(-1, r.makerShare().valueAt(0));
        r.onAccepted(10, MAKER_1, 300);
        r.onAccepted(20, NOISE_1, 100);
        assertEquals(1_000, r.makerShare().valueAt(15));
        assertEquals(750, r.makerShare().valueAt(20));
        r.onGone(30, MAKER_1);
        r.onGone(40, NOISE_1);
        assertEquals(-1, r.makerShare().valueAt(40));
    }
}
