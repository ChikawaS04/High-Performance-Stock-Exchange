package engine;

import model.Side;

/**
 * Framework-free seam the MatchingEngine uses to report every change to its displayed (lit) book
 * as it makes it (P23-1, market by order). Primitive arguments only, zero allocation, no com.lmax or
 * io.netty: the handler turns each callback into an L3 event on its own ring.
 *
 * <p>Every call names an order by its public reference ({@code Order#getPublicRef}), never by its
 * order id or participant. Midpoint pegs are never displayed, so nothing here ever names one.
 *
 * <p>One rule removes an order from its level: its displayed size reaching 0. A full fill is therefore
 * its last {@link #onDisplayedExecute} with no delete after it, and an iceberg whose tip is exhausted
 * with reserve left is an execute to 0 followed by {@link #onDisplayedAdd} with the same reference at
 * the back of the level (Phase 14 D7: the same order, losing time priority). A delete always means the
 * order left by cancel.
 *
 * <p>Ordering against the execution listener (P23-1 amendment d): the add for a resting order fires
 * after {@code onAccepted}, and an execute fires after the {@code onFill} of the same trade, so a
 * listener that numbers execution reports knows which report each change belongs to. A delete fires
 * inside {@code cancelOrder}, before the caller reports the cancel.
 */
public interface DisplayedBookListener {

    /** A displayed order joins the back of the queue at {@code price}, showing {@code displayQty}. */
    void onDisplayedAdd(long ref, Side side, long price, long displayQty);

    /** A resting displayed order trades {@code executedQty} of its displayed size in trade {@code tradeId}. */
    void onDisplayedExecute(long ref, Side side, long price, long executedQty, long tradeId);

    /** A displayed order showing {@code displayQty} leaves the book by cancel. */
    void onDisplayedDelete(long ref, Side side, long price, long displayQty);

    /** No-op default, so an engine with no L3 consumer reports nothing. */
    DisplayedBookListener NO_OP = new DisplayedBookListener() {
        @Override public void onDisplayedAdd(long r, Side s, long p, long q) { }
        @Override public void onDisplayedExecute(long r, Side s, long p, long q, long t) { }
        @Override public void onDisplayedDelete(long r, Side s, long p, long q) { }
    };
}
