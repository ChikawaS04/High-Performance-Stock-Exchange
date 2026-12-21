package risk;

import event.ExecutionEvent;
import gateway.OrderGateway;
import model.Side;
import org.agrona.collections.Long2ObjectHashMap;

import java.util.ArrayList;
import java.util.List;

/**
 * What the outbound recording says each external participant did since the last cleared close (P24-6): the cash and
 * shares its fills moved, the same at every SESSION_CLOSED in between, and the last trade's price. Read once at
 * start-up on the loader's thread from {@link ExposureHistory#scan}; the fills from the base's close seq (exclusive)
 * to the recording's end at start (inclusive). Every later event reaches the stage on the ring, so each fill is
 * counted exactly once.
 *
 * <p>Amounts are kept exactly or not at all: a value out of range marks its participant broken, and the stage then
 * refuses its orders.
 */
final class ExposureRebuild {

    /** One participant's moves since the base. */
    static final class Moves {
        long cash;
        long position;
        boolean broken;
        /** The values at each close, aligned with {@link #closeDates}, filled in lazily. */
        final List<long[]> atClose = new ArrayList<>();
    }

    private static final long MAX_AMOUNT = 1L << 61;

    final long afterSeq;
    final long throughSeq;
    private final Long2ObjectHashMap<Moves> moves = new Long2ObjectHashMap<>();
    private final List<Integer> closeDates = new ArrayList<>();
    private long lastTrade = -1L;
    private long events;
    private long fills;

    ExposureRebuild(long afterSeq, long throughSeq) {
        this.afterSeq = afterSeq;
        this.throughSeq = throughSeq;
    }

    /** One recorded event, in seq order. */
    void onEvent(ExecutionEvent e) {
        events++;
        switch (e.eventType) {
            case ORDER_PARTIALLY_FILLED, ORDER_FILLED -> {
                fills++;
                lastTrade = e.price;
                boolean aggressorBuys = e.aggressorSide == Side.BUY;
                fill(e.aggressorParticipantId, aggressorBuys, e.price, e.filledQuantity);
                fill(e.passiveParticipantId, !aggressorBuys, e.price, e.filledQuantity);
            }
            case SESSION_CLOSED -> closeDates.add(e.businessDate);
            default -> { }
        }
    }

    private void fill(long participantId, boolean buy, long price, long quantity) {
        if (participantId == OrderGateway.HOUSE_PARTICIPANT_ID || participantId <= 0L) return;
        Moves m = moves(participantId);
        long high = Math.multiplyHigh(price, quantity);
        long value = price * quantity;
        if (high != 0L || value < 0L || value > MAX_AMOUNT) {
            m.broken = true;
            return;
        }
        m.cash += buy ? -value : value;
        m.position += buy ? quantity : -quantity;
        if (m.cash > MAX_AMOUNT || m.cash < -MAX_AMOUNT || m.position > MAX_AMOUNT || m.position < -MAX_AMOUNT) {
            m.broken = true;
        }
    }

    /** Brings {@code m}'s values at each close up to date before it moves again. */
    private Moves moves(long participantId) {
        Moves m = moves.get(participantId);
        if (m == null) {
            m = new Moves();
            moves.put(participantId, m);
        }
        while (m.atClose.size() < closeDates.size()) m.atClose.add(new long[] {m.cash, m.position});
        return m;
    }

    /** What {@code participantId} did, with a value at every close; all zero when it did nothing. */
    Moves of(long participantId) {
        Moves m = moves.get(participantId);
        if (m == null) {
            m = new Moves();
            while (m.atClose.size() < closeDates.size()) m.atClose.add(new long[] {0L, 0L});
            return m;
        }
        return moves(participantId);
    }

    List<Integer> closeDates() {
        return closeDates;
    }

    /** The last trade's price, or -1 when the history holds none. */
    long lastTrade() {
        return lastTrade;
    }

    long events() {
        return events;
    }

    long fills() {
        return fills;
    }
}
