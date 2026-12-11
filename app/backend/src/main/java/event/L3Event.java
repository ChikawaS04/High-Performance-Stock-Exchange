package event;

import model.Side;

/**
 * Mutable carrier for the L3 ring (matching engine -> L3 book builder), P23-1. Pre-allocated once per
 * slot and reused, like {@link ExecutionEvent} and {@link BookSnapshotEvent}. Framework-free: only its
 * factory touches com.lmax.
 *
 * <p>Slot-reuse discipline: every field is written on every publish
 * ({@code MatchingEngineHandler.publishL3}); a field that does not apply carries -1 (null for side).
 *
 * <p>No owner, participant or order id is ever carried (D1): an order is named only by {@link #ref}.
 *
 * <p>{@link #execSeq} ties each change to the execution report of the same change (amendment d): the
 * ORDER_ACCEPTED for an ADD, the fill for an EXECUTE (and for the ADD of the iceberg refresh it caused),
 * the ORDER_CANCELLED for a DELETE, and the last execution seq for RESET and the image ADDs after it.
 * A BOOK frame with {@code lastSeq} S therefore equals the L3 book after every event with execSeq at
 * most S. The L3 sequence number is not here: the builder assigns it (P23-2).
 */
public final class L3Event {

    public L3EventType type;
    public long ref;            // public order reference; -1 on RESET
    public Side side;           // the order's side; null on RESET
    public long price;          // the order's limit price (units of $0.0001); -1 on RESET
    public long qty;            // ADD: displayed size; EXECUTE: executed size; DELETE: displayed size left; -1 on RESET
    public long tradeId;        // EXECUTE only; -1 otherwise
    public long execSeq;        // seq of the execution report of the same change (see above)
    public int  businessDate;   // the open session's business date (YYYYMMDD); -1 while closed
    public long timestamp;      // the causing command's timestamp (epoch nanos); the last command's for an image
    public long commandSeq;     // inbound seq of the causing command; -1 for RESET and image ADDs
}
