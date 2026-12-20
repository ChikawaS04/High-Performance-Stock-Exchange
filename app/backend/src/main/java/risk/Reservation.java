package risk;

/** What one order of an external participant holds: cash for a buy, shares for a sell. Pooled; stage thread only. */
final class Reservation {
    Exposure owner;
    long orderId;
    /** The inbound seq of its NEW: how its events are known until it rests. */
    long seq;
    boolean buy;
    /** Rests when not filled, so it counts as an open order. */
    boolean gtc;
    /** Units per share reserved: the limit price, or the collar's upper bound for a peg. */
    long unitPrice;
    long remaining;
    /** The next in the in-flight queue or the free list. */
    Reservation next;
}
