package model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The public reference on an Order (P23-1, D2): none until assigned, set exactly once, never -1 or 0. */
class OrderPublicRefTest {

    private static Order order() {
        return new Order(1L, 1L, Side.BUY, 10, 1_500_000L, 1L, TimeInForce.GTC, 0, OrdType.LIMIT);
    }

    @Test
    void anOrderHasNoReferenceUntilOneIsAssigned() {
        Order o = order();
        assertEquals(Order.NO_REF, o.getPublicRef());

        o.assignPublicRef(41L);
        assertEquals(41L, o.getPublicRef());
    }

    @Test
    void aReferenceIsAssignedOnlyOnce() {
        Order o = order();
        o.assignPublicRef(41L);

        assertThrows(IllegalStateException.class, () -> o.assignPublicRef(42L));
        assertEquals(41L, o.getPublicRef());
    }

    @Test
    void minusOneAndZeroAreNeverReferences() {
        assertThrows(IllegalArgumentException.class, () -> order().assignPublicRef(Order.NO_REF));
        assertThrows(IllegalArgumentException.class, () -> order().assignPublicRef(0L));
    }

    @Test
    void restoreKeepsTheReferenceAndTheLegacyFormHasNone() {
        Order withRef = Order.restore(1L, 1L, Side.SELL, 10, 1_500_000L, Status.OPEN, 1L, TimeInForce.GTC, 0, 10,
                OrdType.LIMIT, -7L);
        Order legacy = Order.restore(1L, 1L, Side.SELL, 10, 1_500_000L, Status.OPEN, 1L, TimeInForce.GTC, 0, 10,
                OrdType.LIMIT);

        assertEquals(-7L, withRef.getPublicRef());
        assertEquals(Order.NO_REF, legacy.getPublicRef());
        assertThrows(IllegalArgumentException.class, () -> Order.restore(1L, 1L, Side.SELL, 10, 1_500_000L,
                Status.OPEN, 1L, TimeInForce.GTC, 0, 10, OrdType.LIMIT, 0L));
    }
}
