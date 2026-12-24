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
    /** A recovered buy peg that no reference has priced yet (P24-6): it holds no cash until one does. */
    boolean unpriced;
    long remaining;
    /** The stage has published a CANCEL for it (P24-7a-2), so it does not publish another. */
    boolean cancelSent;
    /** The next in the in-flight queue or the free list. */
    Reservation next;
}
