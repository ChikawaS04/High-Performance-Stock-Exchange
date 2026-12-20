package risk;

/**
 * One participant's limits, the venue's defaults already applied (P24-5, V17).
 *
 * @param maxOrderQuantity shares
 * @param maxOrderNotional units of $0.0001
 * @param collarBps        basis points either side of the reference price
 * @param maxOpenOrders    resting orders, and GTC orders on their way to the book
 * @param maxPosition      shares held plus open buys; {@link #NO_POSITION_LIMIT} for none
 */
public record RiskLimits(long maxOrderQuantity, long maxOrderNotional, int collarBps, int maxOpenOrders,
                         long maxPosition) {

    public static final long NO_POSITION_LIMIT = -1L;
}
