package risk;

/**
 * Why the venue refused a NEW (or, for {@link #TRADING_NOT_PERMITTED}, any command) before it was sequenced
 * (P24-5, D11). On the wire as {@code "reason"} on the seq-less ORDER_REJECTED, and counted in {@code /health}.
 * Never journaled, so never an SBE value: the recorded {@code event.RejectReason} is another thing.
 *
 * <p>The order is the order of the checks.
 */
public enum RiskReason {
    /** The channel may not trade: signed out, a viewer, or an API key without the trade scope. */
    TRADING_NOT_PERMITTED,
    /** The account is not loaded, or what it has at stake is not known. */
    RISK_UNAVAILABLE,
    PARTICIPANT_INACTIVE,
    /** CREDO Demo while its account is being reset, or until the date that closed has cleared (P24-7a-2). */
    DEMO_RESET,
    TRADER_INACTIVE,
    /** More shares than the largest order allowed. */
    ORDER_SIZE,
    /** Worth more than the largest order allowed. */
    ORDER_NOTIONAL,
    /** There is nothing to measure the price against: no trade, no candle and no market open. */
    NO_REFERENCE_PRICE,
    PRICE_COLLAR,
    OPEN_ORDERS,
    BUYING_POWER,
    /** A sell of more shares than are held and not already offered. */
    INSUFFICIENT_POSITION,
    /** A buy that could take the position above its limit. */
    POSITION_LIMIT;

    static final int COUNT = values().length;
}
