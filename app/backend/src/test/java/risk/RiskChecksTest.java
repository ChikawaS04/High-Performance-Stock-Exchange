package risk;

import event.OrderEvent;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static risk.RiskOrders.*;
import static risk.RiskReason.*;

/** Each check at its boundary, and their order (P24-5, D11). */
class RiskChecksTest {

    /** 100 shares, $10,000, 10%, 3 open orders, 200 shares held at most. */
    private static final RiskLimits LIMITS = limits(100L, 100_000_000L, 1_000, 3, 200L);

    private static Exposure wallet(long cash, long position) {
        return new Exposure(FIRM, true, LIMITS, cash, position);
    }

    private static Exposure rich() {
        return wallet(1_000_000_000_000L, 100L);
    }

    private static RiskReason check(Exposure x, OrderEvent order) {
        return RiskChecks.check(x, false, order, PX);
    }

    @Test
    void whoMayTrade() {
        OrderEvent o = limit(1L, Side.BUY, PX, 1L);
        assertNull(check(rich(), o));
        assertEquals(RISK_UNAVAILABLE, check(null, o));
        Exposure broken = rich();
        broken.broken = true;
        assertEquals(RISK_UNAVAILABLE, check(broken, o));
        Exposure suspended = rich();
        suspended.active = false;
        assertEquals(PARTICIPANT_INACTIVE, check(suspended, o));
        assertEquals(TRADER_INACTIVE, RiskChecks.check(rich(), true, o, PX));
    }

    @Test
    void orderSize() {
        assertNull(check(rich(), limit(1L, Side.BUY, PX, 100L)));
        assertEquals(ORDER_SIZE, check(rich(), limit(1L, Side.BUY, PX, 101L)));
        assertEquals(ORDER_SIZE, check(rich(), limit(1L, Side.BUY, PX, 0L)));
    }

    @Test
    void orderNotional() {
        assertNull(check(rich(), limit(1L, Side.BUY, PX, 100L)), "exactly $10,000");
        assertEquals(ORDER_NOTIONAL, check(rich(), limit(1L, Side.BUY, PX + 100L, 100L)));
        assertEquals(ORDER_NOTIONAL, check(rich(), limit(1L, Side.SELL, PX + 100L, 100L)), "a sell counts too");
    }

    @Test
    void priceCollarIsInclusiveAndTwoSided() {
        for (Side side : Side.values()) {
            assertNull(check(rich(), limit(1L, side, 1_100_000L, 1L)));
            assertEquals(PRICE_COLLAR, check(rich(), limit(1L, side, 1_100_100L, 1L)));
            assertNull(check(rich(), limit(1L, side, 900_000L, 1L)));
            assertEquals(PRICE_COLLAR, check(rich(), limit(1L, side, 899_900L, 1L)));
        }
    }

    @Test
    void noReferenceRefusesLimitsAndPegs() {
        for (long none : new long[]{-1L, 0L, RiskChecks.MAX_REFERENCE + 1L}) {
            assertEquals(NO_REFERENCE_PRICE, RiskChecks.check(rich(), false, limit(1L, Side.BUY, PX, 1L), none));
            for (TimeInForce tif : TimeInForce.values()) {
                for (Side side : Side.values()) {
                    assertEquals(NO_REFERENCE_PRICE, RiskChecks.check(rich(), false, peg(FIRM, 1L, side, 1L, tif), none));
                }
            }
        }
    }

    @Test
    void openOrdersCountOnlyOrdersThatRest() {
        Exposure x = rich();
        x.openOrders = 2;
        assertNull(check(x, limit(1L, Side.BUY, PX, 1L)));
        x.openOrders = 3;
        assertEquals(OPEN_ORDERS, check(x, limit(1L, Side.BUY, PX, 1L)));
        assertEquals(OPEN_ORDERS, check(x, peg(FIRM, 1L, Side.BUY, 1L, TimeInForce.GTC)));
        for (TimeInForce tif : new TimeInForce[]{TimeInForce.IOC, TimeInForce.FOK}) {
            assertNull(check(x, order(FIRM, 1L, Side.BUY, PX, 1L, tif)));
            assertNull(check(x, peg(FIRM, 1L, Side.BUY, 1L, tif)));
        }
    }

    @ParameterizedTest
    @EnumSource(TimeInForce.class)
    void buyingPowerCoversTheLimitPriceInEveryTif(TimeInForce tif) {
        assertNull(check(wallet(10L * PX, 0L), order(FIRM, 1L, Side.BUY, PX, 10L, tif)));
        assertEquals(BUYING_POWER, check(wallet(10L * PX - 1L, 0L), order(FIRM, 1L, Side.BUY, PX, 10L, tif)));
        assertNull(check(wallet(0L, 10L), order(FIRM, 1L, Side.SELL, PX, 10L, tif)), "a sell needs no cash");
    }

    @ParameterizedTest
    @EnumSource(TimeInForce.class)
    void aPegBuyCountsAtTheCollarsUpperBound(TimeInForce tif) {
        long upper = 1_100_000L;
        assertNull(check(wallet(10L * upper, 0L), peg(FIRM, 1L, Side.BUY, 10L, tif)));
        assertEquals(BUYING_POWER, check(wallet(10L * upper - 1L, 0L), peg(FIRM, 1L, Side.BUY, 10L, tif)));
        assertNull(check(rich(), peg(FIRM, 1L, Side.BUY, 90L, tif)));
        assertEquals(ORDER_NOTIONAL, check(rich(), peg(FIRM, 1L, Side.BUY, 91L, tif)));
    }

    @Test
    void anIcebergCountsInFull() {
        OrderEvent iceberg = limit(1L, Side.BUY, PX, 10L);
        iceberg.maxFloor = 1L;
        assertNull(check(wallet(10L * PX, 0L), iceberg));
        assertEquals(BUYING_POWER, check(wallet(10L * PX - 1L, 0L), iceberg));
    }

    @Test
    void sellsAreLimitedToWhatIsHeldAndNotOffered() {
        Exposure x = wallet(0L, 50L);
        x.openSellQuantity = 20L;
        assertNull(check(x, limit(1L, Side.SELL, PX, 30L)));
        assertEquals(INSUFFICIENT_POSITION, check(x, limit(1L, Side.SELL, PX, 31L)));
        assertEquals(INSUFFICIENT_POSITION, check(wallet(0L, 0L), limit(1L, Side.SELL, PX, 1L)));
    }

    @Test
    void aPositionLimitCountsOpenBuys() {
        Exposure x = rich();
        x.openBuyQuantity = 40L;
        assertNull(check(x, limit(1L, Side.BUY, PX, 60L)));
        assertEquals(POSITION_LIMIT, check(x, limit(1L, Side.BUY, PX, 61L)));
        x.limits = limits(100L, 100_000_000L, 1_000, 3, RiskLimits.NO_POSITION_LIMIT);
        assertNull(check(x, limit(1L, Side.BUY, PX, 100L)));
    }

    /** One order that fails everything: each repair uncovers the next reason in D11's order. */
    @Test
    void theFirstFailingCheckAnswers() {
        Exposure x = new Exposure(FIRM, false, limits(100L, 100_000_000L, 1_000, 0, 0L), 0L, 0L);
        OrderEvent o = limit(1L, Side.BUY, 2_000_000L, 101L);
        assertEquals(PARTICIPANT_INACTIVE, RiskChecks.check(x, true, o, -1L));
        x.active = true;
        assertEquals(TRADER_INACTIVE, RiskChecks.check(x, true, o, -1L));
        assertEquals(ORDER_SIZE, RiskChecks.check(x, false, o, -1L));
        o.quantity = 100L;
        assertEquals(ORDER_NOTIONAL, RiskChecks.check(x, false, o, -1L));
        o.quantity = 10L;
        assertEquals(NO_REFERENCE_PRICE, RiskChecks.check(x, false, o, -1L));
        assertEquals(PRICE_COLLAR, RiskChecks.check(x, false, o, PX));
        o.price = PX;
        assertEquals(OPEN_ORDERS, RiskChecks.check(x, false, o, PX));
        x.limits = limits(100L, 100_000_000L, 1_000, 1, 0L);
        assertEquals(BUYING_POWER, RiskChecks.check(x, false, o, PX));
        x.cash = 10L * PX;
        assertEquals(POSITION_LIMIT, RiskChecks.check(x, false, o, PX));
        x.limits = limits(100L, 100_000_000L, 1_000, 1, 10L);
        assertNull(RiskChecks.check(x, false, o, PX));
    }

    /** The widest limits V17 allows against the largest price and quantity a frame can carry. */
    @Test
    void theLargestOrdersAreRefusedWithoutWrapping() {
        Exposure x = new Exposure(FIRM, true, limits(1_000_000L, 1_000_000_000_000_000L, 10_000, 10_000,
                RiskLimits.NO_POSITION_LIMIT), 1L << 60, 1L << 60);
        for (Side side : Side.values()) {
            assertEquals(ORDER_SIZE, check(x, limit(1L, side, Long.MAX_VALUE, Integer.MAX_VALUE)));
            assertEquals(ORDER_NOTIONAL, check(x, limit(1L, side, Long.MAX_VALUE, 2L)), "2 x MAX wraps to -2");
            assertEquals(ORDER_NOTIONAL, check(x, limit(1L, side, Long.MAX_VALUE, 1_000_000L)));
            assertEquals(ORDER_NOTIONAL, check(x, limit(1L, side, 1_000_000_100L, 1_000_000L)));
            assertNull(RiskChecks.check(x, false, limit(1L, side, 1_000_000_000L, 1_000_000L), 1_000_000_000L));
            assertEquals(ORDER_NOTIONAL, RiskChecks.check(x, false, peg(FIRM, 1L, side, 1_000_000L, TimeInForce.GTC),
                    RiskChecks.MAX_REFERENCE));
        }
    }
}
