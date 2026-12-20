package risk;

import event.ExecutionEvent;
import event.OrderEvent;
import model.Side;
import model.TimeInForce;
import org.agrona.collections.Long2ObjectHashMap;
import org.agrona.collections.LongHashSet;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Every external participant's exposure, and the orders behind it (P24-5, D12). One thread only: the stage's.
 *
 * <p><b>Reservation.</b> {@link #reserve} takes what an order can cost the moment it passes, so the next NEW sees it
 * although the engine has not. Until the engine answers, the order is in flight and known by the inbound seq of its
 * NEW, never by its ClOrdID: an ORDER_REJECTED for a failed cancel or a duplicate NEW carries the id of another
 * order, which may be resting. ORDER_ACCEPTED moves it to the resting table, where fills and cancels find it by
 * participant and id. The engine answers commands in order, so the in-flight orders are a queue.
 *
 * <p>The internal participant has no exposure here, so its side of a trade is skipped.
 *
 * <p>Zero allocation in a steady state: reservations are pooled and the tables grow only at a new high.
 */
final class RiskBook {

    private final LongSupplier marketOpen;
    private final Consumer<RiskNotice> notices;

    private final Long2ObjectHashMap<Exposure> byParticipant = new Long2ObjectHashMap<>();
    private final List<Exposure> exposures = new ArrayList<>();
    private final LongHashSet disabledTraders = new LongHashSet();

    private final RestingOrders resting = new RestingOrders();
    private Reservation inFlightHead;
    private Reservation inFlightTail;
    private Reservation free;

    private long lastTrade = -1L;
    private long lastClose = -1L;
    private int sessionDate;

    /**
     * @param marketOpen the cached market open in units, not positive when there is none
     * @param notices    where {@link RiskNotice}s go; must not block
     */
    RiskBook(LongSupplier marketOpen, Consumer<RiskNotice> notices) {
        this.marketOpen = marketOpen;
        this.notices = notices;
    }

    /** The last trade this process saw, of any date; else the newest candle's close; else the market open. */
    long reference() {
        if (RiskChecks.usableReference(lastTrade)) return lastTrade;
        if (RiskChecks.usableReference(lastClose)) return lastClose;
        return marketOpen.getAsLong();
    }

    /** Checks a NEW of an external participant: null when it may pass. Changes nothing. */
    RiskReason check(OrderEvent order) {
        return RiskChecks.check(byParticipant.get(order.participantId), disabledTraders.contains(order.traderId), order,
                reference());
    }

    /** Takes what a checked order can cost. {@code seq} is the inbound seq its NEW will have. */
    void reserve(OrderEvent order, long seq) {
        Reservation r = free;
        if (r == null) {
            r = new Reservation();
        } else {
            free = r.next;
        }
        r.owner = byParticipant.get(order.participantId);
        r.orderId = order.orderId;
        r.seq = seq;
        r.buy = order.side == Side.BUY;
        r.gtc = order.tif == TimeInForce.GTC;
        r.unitPrice = RiskChecks.unitPrice(order, r.owner.limits, reference());
        r.remaining = order.quantity;
        r.next = null;
        if (inFlightTail == null) {
            inFlightHead = r;
        } else {
            inFlightTail.next = r;
        }
        inFlightTail = r;
        r.owner.reserve(r);
    }

    /** One event of the engine's, in outbound order. */
    void onEvent(ExecutionEvent e) {
        while (inFlightHead != null && inFlightHead.seq < e.commandSeq) {
            // The engine has gone past a NEW without ending it here: what this account holds is no longer known.
            breakAccount(inFlightHead.owner);
            end(popInFlight());
        }
        switch (e.eventType) {
            case ORDER_PARTIALLY_FILLED, ORDER_FILLED -> {
                lastTrade = e.price;
                boolean aggressorBuys = e.aggressorSide == Side.BUY;
                fill(e.aggressorParticipantId, e.aggressorOrderId, aggressorBuys, e);
                fill(e.passiveParticipantId, e.passiveOrderId, !aggressorBuys, e);
            }
            case ORDER_ACCEPTED -> {
                if (inFlight(e)) {
                    Reservation r = popInFlight();
                    if (!resting.add(r)) {
                        breakAccount(r.owner);
                        end(r);
                    }
                }
            }
            case ORDER_REJECTED, ORDER_EXPIRED -> {
                if (inFlight(e)) end(popInFlight());
            }
            case ORDER_CANCELLED -> {
                Reservation r = resting.get(e.ownerParticipantId, e.orderId);
                if (r != null) {
                    resting.remove(r);
                    end(r);
                }
            }
            case SESSION_OPENED -> sessionDate = e.businessDate;
            case SESSION_CLOSED -> {
                for (int i = 0; i < exposures.size(); i++) exposures.get(i).close(e.businessDate);
            }
        }
    }

    /** Whether {@code e} answers the oldest NEW in flight. */
    private boolean inFlight(ExecutionEvent e) {
        return inFlightHead != null && inFlightHead.seq == e.commandSeq;
    }

    private void fill(long participantId, long orderId, boolean buy, ExecutionEvent e) {
        Exposure x = byParticipant.get(participantId);
        if (x == null) return;
        boolean wasBroken = x.broken;
        x.fill(buy, e.price, e.filledQuantity);
        if (x.broken && !wasBroken) notices.accept(new RiskNotice.Broken(participantId));

        // The NEW being answered, or a resting order: the passive one, or a peg the new order set against another.
        boolean head = inFlight(e) && inFlightHead.orderId == orderId && inFlightHead.owner == x;
        Reservation r = head ? inFlightHead : resting.get(participantId, orderId);
        if (r == null) return;
        x.release(r, e.filledQuantity);
        if (r.remaining <= 0L) {
            if (head) {
                popInFlight();
            } else {
                resting.remove(r);
            }
            end(r);
        }
    }

    /** Releases what {@code r} still holds and returns it to the pool; it is in no table any more. */
    private void end(Reservation r) {
        r.owner.release(r, r.remaining);
        r.owner.closed(r);
        r.owner = null;
        r.next = free;
        free = r;
    }

    private Reservation popInFlight() {
        Reservation r = inFlightHead;
        inFlightHead = r.next;
        if (inFlightHead == null) inFlightTail = null;
        return r;
    }

    private void breakAccount(Exposure x) {
        if (x.broken) return;
        x.broken = true;
        notices.accept(new RiskNotice.Broken(x.participantId));
    }

    void apply(RiskUpdate update) {
        switch (update) {
            case RiskUpdate.Open o -> {
                if (byParticipant.containsKey(o.participantId())) return;   // never re-based on a later row
                Exposure x = new Exposure(o.participantId(), o.active(), o.limits(), o.cash(), o.position());
                byParticipant.put(o.participantId(), x);
                exposures.add(x);
                if (x.broken) notices.accept(new RiskNotice.Broken(x.participantId));
            }
            case RiskUpdate.Change c -> {
                Exposure x = byParticipant.get(c.participantId());
                x.active = c.active();
                x.limits = c.limits();
            }
            case RiskUpdate.Ledger l -> {
                Exposure x = byParticipant.get(l.participantId());
                boolean wasBroken = x.broken;
                x.ledger(l.businessDate(), l.cashDelta(), l.quantityDelta());
                if (x.broken && !wasBroken) notices.accept(new RiskNotice.Broken(x.participantId));
            }
            case RiskUpdate.Cleared c -> {
                Exposure x = byParticipant.get(c.participantId());
                RiskNotice.Mismatch m = x == null ? null : x.compare(c.businessDate(), c.cash(), c.position());
                if (m != null) notices.accept(m);
            }
            case RiskUpdate.DisabledTraders d -> {
                disabledTraders.clear();
                for (long id : d.traderIds()) disabledTraders.add(id);
            }
            case RiskUpdate.LastClose c -> lastClose = c.price();
        }
    }

    /** The business date of the last session opened here; 0 before the first. */
    int sessionDate() {
        return sessionDate;
    }

    /** For tests and the soak's end check: stage thread, or after it has stopped. */
    Exposure exposure(long participantId) {
        return byParticipant.get(participantId);
    }

    int restingOrders() {
        return resting.size();
    }

    boolean nothingInFlight() {
        return inFlightHead == null;
    }
}
