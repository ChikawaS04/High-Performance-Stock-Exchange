package risk;

import event.ExecutionEvent;
import event.OrderEvent;
import gateway.OrderGateway;
import model.Side;
import model.TimeInForce;
import org.agrona.collections.Long2ObjectHashMap;
import org.agrona.collections.LongHashSet;
import util.VenueStatus;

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
 * <p><b>After a restart (P24-6).</b> {@link RiskUpdate.Recovered} puts back what recovery left resting, once the
 * stage has read every event replay published: those events came before that state, so they move cash and position
 * but no reservation (no reservation exists for them yet). Any other participant a fill names before its account is
 * read is held {@link Exposure#pending pending}, and its {@link RiskUpdate.Open} adds the rebuilt wallet under it.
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
    /** Recovered buy pegs no reference has priced yet (P24-6); empty in a steady state. */
    private final List<Reservation> unpriced = new ArrayList<>();

    private long lastTrade = -1L;
    private long lastClose = -1L;
    private int sessionDate;
    /** The newest SESSION_CLOSED dates this process read, oldest first in ring order (P24-6). */
    private final int[] closedDates = new int[Exposure.CLOSINGS];
    private int closed;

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

    /** Checks a NEW of an external participant: null when it may pass. Changes nothing but a peg's first price. */
    RiskReason check(OrderEvent order) {
        if (!unpriced.isEmpty()) priceRecoveredPegs();   // a market open can arrive with no event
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
                if (!unpriced.isEmpty()) priceRecoveredPegs();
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
                closedDates[closed++ % closedDates.length] = e.businessDate;
            }
        }
    }

    /** Whether {@code e} answers the oldest NEW in flight. */
    private boolean inFlight(ExecutionEvent e) {
        return inFlightHead != null && inFlightHead.seq == e.commandSeq;
    }

    private void fill(long participantId, long orderId, boolean buy, ExecutionEvent e) {
        Exposure x = byParticipant.get(participantId);
        if (x == null) {
            if (participantId == OrderGateway.HOUSE_PARTICIPANT_ID || participantId <= 0L) return;
            x = pending(participantId);   // traded before its account was read: only after a restart
        }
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
        if (r.unpriced) {
            unpriced.remove(r);
            r.unpriced = false;
            r.owner.unpricedPegs--;
        }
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
                Exposure x = byParticipant.get(o.participantId());
                if (x != null && x.loaded) return;   // never re-based on a later row
                if (x == null) x = pending(o.participantId());
                boolean wasBroken = x.broken;
                x.rebase(o.active(), o.limits(), o.cash(), o.position(), o.closingDates(), o.closingCash(),
                        o.closingPosition());
                if (x.broken && !wasBroken) notices.accept(new RiskNotice.Broken(x.participantId));
                if (!unpriced.isEmpty()) priceRecoveredPegs();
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
            case RiskUpdate.LastClose c -> {
                lastClose = c.price();
                if (!unpriced.isEmpty()) priceRecoveredPegs();
            }
            case RiskUpdate.LastTrade t -> {
                if (lastTrade < 0L) lastTrade = t.price();   // a trade this process saw is newer
                if (!unpriced.isEmpty()) priceRecoveredPegs();
            }
            case RiskUpdate.Recovered r -> recover(r);
        }
    }

    /**
     * An account the stage did not hold (P24-6). It did nothing here before now, so at each close this process read
     * it held nothing of its own: its wallet, added when it is loaded, is its whole value at those closes.
     */
    private Exposure pending(long participantId) {
        Exposure x = Exposure.pending(participantId);
        int seen = Math.min(closed, closedDates.length);
        for (int i = closed - seen; i < closed; i++) x.close(closedDates[i % closedDates.length]);
        byParticipant.put(participantId, x);
        exposures.add(x);
        return x;
    }

    /**
     * Puts back what recovery left resting (P24-6): each order of a participant other than the house, reserved as
     * if it had just been accepted. A buy peg waits for a reference ({@link #priceRecoveredPegs}).
     */
    private void recover(RiskUpdate.Recovered recovered) {
        int date = VenueStatus.sessionDate(recovered.sessionWord());
        if (date > 0) sessionDate = date;
        for (RecoveredOrder o : recovered.orders()) {
            if (o.participantId() == OrderGateway.HOUSE_PARTICIPANT_ID || o.participantId() <= 0L) continue;
            Exposure x = byParticipant.get(o.participantId());
            if (x == null) x = pending(o.participantId());
            Reservation r = new Reservation();
            r.owner = x;
            r.orderId = o.orderId();
            r.seq = -1L;
            r.buy = o.buy();
            r.gtc = true;   // only a GTC order rests
            r.unitPrice = o.pegged() ? 0L : o.price();
            r.remaining = o.quantity();
            if (!resting.add(r)) {
                breakAccount(x);
                continue;
            }
            x.reserve(r);
            if (o.pegged() && o.buy()) {
                r.unpriced = true;
                x.unpricedPegs++;
                unpriced.add(r);
            }
        }
        if (!unpriced.isEmpty()) priceRecoveredPegs();
    }

    /**
     * Prices every recovered buy peg of a loaded account at the collar's upper bound around the reference, now that
     * one exists (P24-6, RiskChecks). Never at zero and never in part: without a reference nothing changes.
     */
    private void priceRecoveredPegs() {
        long reference = reference();
        if (!RiskChecks.usableReference(reference)) return;
        for (int i = unpriced.size() - 1; i >= 0; i--) {
            Reservation r = unpriced.get(i);
            Exposure x = r.owner;
            if (!x.loaded) continue;   // its limits, and so its collar, are not known yet
            long unitPrice = RiskChecks.upper(reference, x.limits);
            unpriced.remove(i);
            r.unpriced = false;
            x.unpricedPegs--;
            if (Math.multiplyHigh(unitPrice, r.remaining) != 0L || unitPrice * r.remaining < 0L) {
                breakAccount(x);
                continue;
            }
            r.unitPrice = unitPrice;
            x.reservedCash += unitPrice * r.remaining;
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

    int unpricedPegs() {
        return unpriced.size();
    }
}
