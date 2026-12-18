package model;

/**
 * One order in the book. It knows its participant, not its trader (P24-3): the trader id is in the journaled
 * command only ({@code codec.OrderEventCodec}), so an order and the snapshot's RestingOrder (schema version 3)
 * carry none. Any engine behaviour per trader needs a trader id here and snapshot schema version 4.
 */
public class Order {

    private long orderID;
    private long timeStamp;
    private Side side;
    private int quantity;
    private long price;
    private Status status;
    private long participantID;
    private TimeInForce tif;
    private int peak;         // iceberg display size (FIX 111 MaxFloor); 0 = not an iceberg (Phase 14)
    private int visibleQty;   // currently displayed slice; always == quantity for a plain order
    private OrdType ordType;  // LIMIT or PEG_MID (FIX 40); a peg carries price == Prices.NA (Phase 14)
    private long publicRef = NO_REF;   // public order reference (P23-1, D2); NO_REF until assigned

    /**
     * The public reference of an order that has none yet (P23-1). A real reference is the inbound
     * seq of the order's NEW command (positive); a stand-in from a schema 2 snapshot is -2 or below.
     */
    public static final long NO_REF = -1L;

    /**
     * Legacy constructor (pre-Phase-14). Kept so no existing caller or test changes
     * meaning; defaults the time in force to GTC, the display size to 0 (a plain order)
     * and the order type to LIMIT (Phase 14 decision J). Delegates to the canonical constructor.
     */
    public Order(long orderID, long timeStamp, Side side, int quantity, long price, long participantID) {
        this(orderID, timeStamp, side, quantity, price, participantID, TimeInForce.GTC, 0, OrdType.LIMIT);
    }

    /**
     * TIF constructor (P14-4). Kept as a delegating overload so callers that carry a time in
     * force but no display size, the pre-P14-7 canonical form, stay unchanged; defaults the
     * display size to 0 and the order type to LIMIT (Phase 14 decision J). Delegates to the
     * canonical constructor.
     */
    public Order(long orderID, long timeStamp, Side side, int quantity, long price, long participantID,
                 TimeInForce tif) {
        this(orderID, timeStamp, side, quantity, price, participantID, tif, 0, OrdType.LIMIT);
    }

    /**
     * TIF + display-size constructor (P14-7). Kept as a delegating overload so callers that carry
     * a time in force and an iceberg display size but no explicit order type, the pre-P14-9
     * canonical form, stay unchanged; defaults the order type to LIMIT (Phase 14 decision J).
     * Delegates to the canonical constructor.
     */
    public Order(long orderID, long timeStamp, Side side, int quantity, long price, long participantID,
                 TimeInForce tif, int peak) {
        this(orderID, timeStamp, side, quantity, price, participantID, tif, peak, OrdType.LIMIT);
    }

    /**
     * Canonical constructor (Phase 14-9). Carries an explicit time in force, an iceberg display
     * size, and an order type. The constructor is where domain validation fires (the gateway
     * builds Orders here), so a null field and the type/display combination rules are rejected
     * here and surface as ORDER_REJECTED through the handler's IllegalArgumentException path
     * (SRS 3.1 / 3.3).
     *
     * <p>Price by type (D1 / D9): a LIMIT order must have a strictly positive price on the
     * one-cent tick; a PEG_MID order carries no price of its own and must be constructed with
     * {@link Prices#NA}, because its executions happen only at the lit-book midpoint.
     *
     * <p>Iceberg rules (D7 / D8): the display size must satisfy 0 &lt;= peak &lt;= quantity; a
     * peak equal to the quantity hides nothing and is normalised to 0, a plain order, BEFORE the
     * time-in-force rule, so a peak==quantity IOC or FOK order is a plain IOC/FOK order rather
     * than a reject; and a genuine iceberg (peak &gt; 0 after normalisation) must be GTC, because
     * a display size has no meaning for an order that never rests. A PEG_MID order cannot be an
     * iceberg (peak must be 0), because a non-displayed order has nothing to display (decision E).
     */
    public Order(long orderID, long timeStamp, Side side, int quantity, long price, long participantID,
                 TimeInForce tif, int peak, OrdType ordType) {

        if (orderID <= 0) { throw new IllegalArgumentException("model.Order ID must be positive"); }
        if (timeStamp <= 0) { throw new IllegalArgumentException("Timestamp must be positive"); }
        if (participantID <= 0) { throw new IllegalArgumentException("Participant ID must be positive"); }
        if (quantity <= 0) { throw new IllegalArgumentException("Quantity must be positive"); }
        if (side == null) { throw new IllegalArgumentException("model.Side cannot be null"); }
        if (tif == null) { throw new IllegalArgumentException("Time in force cannot be null"); }
        if (ordType == null) { throw new IllegalArgumentException("Order type cannot be null"); }

        // Price validation by order type (Phase 14 D1 / D9 / decision E).
        if (ordType == OrdType.LIMIT) {
            if (price <= 0) { throw new IllegalArgumentException("Price must be positive"); }
            if (!Prices.isOnTick(price)) { throw new IllegalArgumentException("Price must be on the one-cent tick"); }
        } else { // PEG_MID
            if (price != Prices.NA) { throw new IllegalArgumentException("A midpoint peg order carries no price (expected Prices.NA)"); }
            if (peak != 0) { throw new IllegalArgumentException("A midpoint peg order cannot be an iceberg"); }
        }

        if (peak < 0) { throw new IllegalArgumentException("Display quantity cannot be negative"); }
        if (peak > quantity) { throw new IllegalArgumentException("Display quantity cannot exceed order quantity"); }
        if (peak == quantity) { peak = 0; }   // hides nothing -> plain order, normalised BEFORE the GTC check
        if (peak > 0 && tif != TimeInForce.GTC) {
            throw new IllegalArgumentException("An iceberg order must be GTC");
        }

        this.orderID = orderID;
        this.timeStamp = timeStamp;
        this.side = side;
        this.quantity = quantity;
        this.price = price;
        this.status = Status.OPEN;
        this.participantID = participantID;
        this.tif = tif;
        this.peak = peak;
        this.ordType = ordType;
        refreshDisplay();   // initialise visibleQty consistently (== quantity for a plain order / peg)
    }

    /** Restore form: assigns every field as given, with no normalisation. Only {@link #restore} calls it. */
    private Order(long orderID, long timeStamp, Side side, int quantity, long price, Status status,
                  long participantID, TimeInForce tif, int peak, int visibleQty, OrdType ordType) {
        this.orderID = orderID;
        this.timeStamp = timeStamp;
        this.side = side;
        this.quantity = quantity;
        this.price = price;
        this.status = status;
        this.participantID = participantID;
        this.tif = tif;
        this.peak = peak;
        this.visibleQty = visibleQty;
        this.ordType = ordType;
    }

    /**
     * Rebuilds a resting order from a snapshot exactly as it was (P15-5, SRS §3.10). The
     * canonical constructor cannot do this: it normalises a peak equal to the quantity to 0,
     * rejects a peak above the quantity (a partly filled iceberg's remaining quantity can be
     * below its peak), recomputes the visible slice (an iceberg mid-slice shows less than its
     * peak) and always starts OPEN.
     *
     * Validation here is structural, for a resting order: positive ids, timestamp and
     * quantity; a resting status (OPEN or PARTIALLY_FILLED); a visible slice in
     * {@code 1..quantity}, at most the peak for an iceberg and equal to the quantity otherwise;
     * the price rule of its type; a resting iceberg is GTC; non-null enums.
     *
     * @throws IllegalArgumentException naming the first field that cannot belong to a resting order
     */
    public static Order restore(long orderID, long timeStamp, Side side, int quantity, long price, Status status,
                                long participantID, TimeInForce tif, int peak, int visibleQty, OrdType ordType) {
        return restore(orderID, timeStamp, side, quantity, price, status, participantID, tif, peak, visibleQty,
                ordType, NO_REF);
    }

    /**
     * As {@link #restore(long, long, Side, int, long, Status, long, TimeInForce, int, int, OrdType)}, with the
     * order's public reference (P23-1, snapshot schema 3). {@link #NO_REF} restores an order without one; 0 is
     * never a reference and is rejected.
     */
    public static Order restore(long orderID, long timeStamp, Side side, int quantity, long price, Status status,
                                long participantID, TimeInForce tif, int peak, int visibleQty, OrdType ordType,
                                long publicRef) {
        if (publicRef == 0) { throw new IllegalArgumentException("A public reference is never 0"); }
        if (orderID <= 0) { throw new IllegalArgumentException("Order ID must be positive: " + orderID); }
        if (timeStamp <= 0) { throw new IllegalArgumentException("Timestamp must be positive: " + timeStamp); }
        if (participantID <= 0) { throw new IllegalArgumentException("Participant ID must be positive: " + participantID); }
        if (quantity <= 0) { throw new IllegalArgumentException("A resting order has positive quantity: " + quantity); }
        if (side == null || tif == null || ordType == null || status == null) {
            throw new IllegalArgumentException("Side, time in force, order type and status cannot be null");
        }
        if (status != Status.OPEN && status != Status.PARTIALLY_FILLED) {
            throw new IllegalArgumentException("A resting order is OPEN or PARTIALLY_FILLED, not " + status);
        }
        if (peak < 0) { throw new IllegalArgumentException("Display quantity cannot be negative: " + peak); }
        if (visibleQty <= 0 || visibleQty > quantity) {
            throw new IllegalArgumentException("Visible quantity " + visibleQty + " outside 1.." + quantity);
        }
        if (peak > 0) {
            if (visibleQty > peak) { throw new IllegalArgumentException("Visible quantity " + visibleQty + " exceeds peak " + peak); }
            if (tif != TimeInForce.GTC) { throw new IllegalArgumentException("A resting iceberg must be GTC"); }
        } else if (visibleQty != quantity) {
            throw new IllegalArgumentException("A plain order shows its whole quantity: visible " + visibleQty + ", quantity " + quantity);
        }
        if (ordType == OrdType.LIMIT) {
            if (price <= 0 || !Prices.isOnTick(price)) { throw new IllegalArgumentException("Limit price must be positive and on the tick: " + price); }
        } else {
            if (price != Prices.NA) { throw new IllegalArgumentException("A midpoint peg order carries no price: " + price); }
            if (peak != 0) { throw new IllegalArgumentException("A midpoint peg order cannot be an iceberg"); }
        }
        Order restored = new Order(orderID, timeStamp, side, quantity, price, status, participantID, tif, peak,
                visibleQty, ordType);
        restored.publicRef = publicRef;
        return restored;
    }

    /**
     * Sets the order's public reference, once (P23-1, D2). The handler assigns the inbound seq of the order's
     * NEW command before the order reaches the engine; L3 events name the order only by this value, never by
     * its order id.
     *
     * @throws IllegalArgumentException for {@link #NO_REF} or 0, which are never references
     * @throws IllegalStateException    if the order already has one
     */
    public void assignPublicRef(long ref) {
        if (ref == NO_REF || ref == 0) { throw new IllegalArgumentException("Not a public reference: " + ref); }
        if (this.publicRef != NO_REF) {
            throw new IllegalStateException("Order " + orderID + " already has public reference " + publicRef);
        }
        this.publicRef = ref;
    }

    public void fill(int fillQty) {
        if (fillQty <= 0) { throw new IllegalArgumentException("Fill quantity must be positive"); }
        if (fillQty > this.quantity) { throw new IllegalArgumentException("Fill quantity exceeds remaining quantity"); }

        int visibleReduction = Math.min(fillQty, this.visibleQty);   // computed before mutating quantity
        this.quantity -= fillQty;
        this.visibleQty -= visibleReduction;
        this.status = (this.quantity == 0) ? Status.FILLED : Status.PARTIALLY_FILLED;
    }

    public void cancel() {
        this.status = Status.CANCELLED;
    }

    /**
     * Marks an unfilled (or partially filled) remainder as expired by time in force
     * (IOC/FOK, Phase 14). Mirrors {@link #cancel()}: a terminal status change only,
     * leaving {@code quantity} as the amount that expired. Distinct from
     * CANCELLED so a trader can tell "you cancelled it" from "its time in force ended it".
     */
    public void expire() {
        this.status = Status.EXPIRED;
    }

    /**
     * Recomputes the displayed slice from the current remaining quantity and the display size
     * (Phase 14 D7): the smaller of the peak and the remaining quantity for an iceberg, the full
     * remaining quantity for a plain order. Called at construction, when the order rests, and on
     * each reload, so {@code visibleQty} always equals {@code quantity} for a plain order and
     * never exceeds it for an iceberg. A peg carries peak 0, so its visible slice equals its
     * quantity (it is simply never read, because pegs are not in the displayed book).
     */
    public void refreshDisplay() {
        this.visibleQty = (peak > 0) ? Math.min(peak, quantity) : quantity;
    }

    public long getOrderID() { return orderID; }
    public long getTimeStamp() { return timeStamp; }
    public Side getSide() { return side; }
    public int getQuantity() { return quantity; }
    public long getPrice() { return price; }
    public Status getStatus() { return status; }
    public long getParticipantID() { return participantID; }
    public TimeInForce getTimeInForce() { return tif; }
    public int getPeak() { return peak; }
    public int getVisibleQty() { return visibleQty; }
    public OrdType getOrdType() { return ordType; }
    public long getPublicRef() { return publicRef; }

    @Override
    public String toString() {
        return "model.Order{" +
                "orderID=" + orderID +
                ", timeStamp=" + timeStamp +
                ", side='" + side + '\'' +
                ", quantity=" + quantity +
                ", price=" + price +
                ", status='" + status + '\'' +
                ", participantID=" + participantID +
                ", tif=" + tif +
                ", peak=" + peak +
                ", visibleQty=" + visibleQty +
                ", ordType=" + ordType +
                '}';
    }
}
