package risk;

import event.OrderEvent;
import model.OrdType;
import model.Side;
import model.TimeInForce;

/**
 * The pre-trade checks on one NEW of an external participant, in D11's order (P24-5). The first that fails is the
 * answer. Pure and allocation-free.
 *
 * <p><b>Notional.</b> A limit order counts at its limit price, an iceberg with its full quantity. A midpoint peg
 * has no price of its own and counts at the collar's upper bound. An order whose notional would not fit a long
 * never reaches a multiplication: the limit is compared by division first.
 *
 * <p><b>Known limitation: a resting peg.</b> A peg is reserved at the collar's upper bound when it is checked, but
 * it fills at the midpoint of the moment it fills. If the market has risen past that bound by then, it fills above
 * its reservation. The wallet is charged the real price, so buying power can become negative. New buys are then
 * refused with BUYING_POWER until sells or a deposit cover it. The order itself is not repriced or cancelled.
 *
 * <p><b>A peg after a restart (P24-6).</b> A recovered resting peg is reserved again at the collar's upper bound
 * around the reference of the moment its account is rebuilt, not the one it was checked against, so its reservation
 * can be higher or lower than before the restart. A recovered buy peg is never reserved at zero or in part: while no
 * reference exists it is not priced at all, and every NEW of its participant is refused with NO_REFERENCE_PRICE until
 * one exists and prices it.
 */
final class RiskChecks {

    /** A reference above this ($100 million a share) is ignored, so the collar's arithmetic cannot overflow. */
    static final long MAX_REFERENCE = 1_000_000_000_000L;

    private static final long BPS = 10_000L;

    private RiskChecks() { }

    /**
     * @param exposure       the participant's, or null when the stage holds none
     * @param traderDisabled the sender may not trade
     * @param reference      the collar's reference price in units, not positive when there is none
     * @return null when the order may pass
     */
    static RiskReason check(Exposure exposure, boolean traderDisabled, OrderEvent order, long reference) {
        // 1. Who.
        if (exposure == null || !exposure.loaded || exposure.broken) return RiskReason.RISK_UNAVAILABLE;
        if (exposure.unpricedPegs > 0) return RiskReason.NO_REFERENCE_PRICE;
        if (!exposure.active) return RiskReason.PARTICIPANT_INACTIVE;
        if (traderDisabled) return RiskReason.TRADER_INACTIVE;

        // 2. How much.
        RiskLimits limits = exposure.limits;
        long quantity = order.quantity;
        if (quantity <= 0L || quantity > limits.maxOrderQuantity()) return RiskReason.ORDER_SIZE;
        boolean known = usableReference(reference);
        boolean peg = order.ordType == OrdType.PEG_MID;
        long unitPrice = unitPrice(order, limits, known ? reference : -1L);
        if (unitPrice > limits.maxOrderNotional() / quantity) return RiskReason.ORDER_NOTIONAL;

        // 3. At what price.
        if (!known) return RiskReason.NO_REFERENCE_PRICE;
        if (!peg && (order.price > upper(reference, limits) || order.price < lower(reference, limits))) {
            return RiskReason.PRICE_COLLAR;
        }

        // 4. How many. An IOC or FOK never rests.
        if (order.tif == TimeInForce.GTC && exposure.openOrders >= limits.maxOpenOrders()) return RiskReason.OPEN_ORDERS;

        if (order.side == Side.BUY) {
            // 5. With what cash.
            if (unitPrice * quantity > exposure.buyingPower()) return RiskReason.BUYING_POWER;
            // 6. Up to what position.
            if (limits.maxPosition() != RiskLimits.NO_POSITION_LIMIT
                    && exposure.position + exposure.openBuyQuantity + quantity > limits.maxPosition()) {
                return RiskReason.POSITION_LIMIT;
            }
        } else if (quantity > exposure.position - exposure.openSellQuantity) {
            return RiskReason.INSUFFICIENT_POSITION;
        }
        return null;
    }

    /** The price an order counts and is reserved at; -1 for a peg with no reference. */
    static long unitPrice(OrderEvent order, RiskLimits limits, long reference) {
        if (order.ordType != OrdType.PEG_MID) return order.price;
        return reference > 0L ? upper(reference, limits) : -1L;
    }

    static boolean usableReference(long reference) {
        return reference > 0L && reference <= MAX_REFERENCE;
    }

    /** The highest price inside the collar, itself allowed. */
    static long upper(long reference, RiskLimits limits) {
        return reference + reference * limits.collarBps() / BPS;
    }

    /** The lowest price inside the collar, itself allowed. */
    static long lower(long reference, RiskLimits limits) {
        return reference - reference * limits.collarBps() / BPS;
    }
}
