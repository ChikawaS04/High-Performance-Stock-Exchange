package soak;

import participant.Bots;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

/**
 * Resting quantity per owner, rebuilt from the public EXEC tape (P22-1, D10): how much of the book
 * each bot supplies, so later phases can see what an outside market maker would need to provide.
 *
 * <p>An ORDER_ACCEPTED sets an order's remaining quantity. A fill sets the aggressor's remaining
 * from the frame and takes the fill quantity off the passive order, which gets no EXEC of its own.
 * A cancel, expiry or reject removes the order, as does a remaining of zero. The quantity counts an
 * iceberg's reserve as well as its display, so it is resting quantity, not the visible BOOK size.
 * Pure.
 */
public final class RestingByOwner {

    private final Map<Long, Long> remaining = new HashMap<>();
    private final Map<Bots.Owner, Long> byOwner = new EnumMap<>(Bots.Owner.class);
    private long total;
    /** Maker share of all resting quantity, in parts per thousand; -1 while nothing rests. */
    private final StepSeries makerShare = new StepSeries(-1);

    public void onAccepted(long t, long orderId, long remainingQty) {
        put(orderId, Math.max(0, remainingQty));
        record(t);
    }

    public void onFill(long t, long aggressorOrderId, long aggressorRemaining, long passiveOrderId, long qty) {
        if (remaining.containsKey(aggressorOrderId)) {
            put(aggressorOrderId, Math.max(0, aggressorRemaining));
        }
        Long p = remaining.get(passiveOrderId);
        if (p != null) {
            put(passiveOrderId, Math.max(0, p - qty));
        }
        record(t);
    }

    public void onGone(long t, long orderId) {
        put(orderId, 0);
        record(t);
    }

    private void put(long orderId, long qty) {
        long before = remaining.getOrDefault(orderId, 0L);
        Bots.Owner o = Bots.owner(orderId);
        byOwner.merge(o, qty - before, Long::sum);
        total += qty - before;
        if (qty == 0) remaining.remove(orderId); else remaining.put(orderId, qty);
    }

    private void record(long t) {
        long maker = byOwner.getOrDefault(Bots.Owner.MAKER, 0L);
        makerShare.set(t, total <= 0 ? -1 : maker * 1_000 / total);
    }

    public long resting(Bots.Owner o) {
        return byOwner.getOrDefault(o, 0L);
    }

    public long total() {
        return total;
    }

    /** Maker share in parts per thousand over time; -1 while nothing rests. */
    public StepSeries makerShare() {
        return makerShare;
    }
}
