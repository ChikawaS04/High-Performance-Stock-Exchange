package event;

/**
 * Market-by-order (L3) event types (P23-1, D4 as changed by P23-0). There is no REDUCE: the venue has
 * no way to shrink a resting order without a trade, so nothing could produce one.
 */
public enum L3EventType {
    /** A displayed order joins the back of the queue at its price (an iceberg refresh re-adds its reference). */
    ADD,
    /** A resting displayed order trades; at displayed size 0 it leaves its level, with no DELETE after it. */
    EXECUTE,
    /** A displayed order leaves the book by cancel. */
    DELETE,
    /** The L3 book starts again from empty; the ADDs that follow, up to the next live event, are its image. */
    RESET
}
