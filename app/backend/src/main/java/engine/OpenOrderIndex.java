package engine;

import model.Order;

/**
 * The resting orders by (participant, client order id) (P24-4, D9): a ClOrdID is unique within a participant and
 * free to be used by another. The order itself is the entry and its own key, so a lookup takes two longs, boxes
 * nothing and builds no key object.
 *
 * <p>Open addressing with linear probing over a power-of-two table at most half full. A removal shifts the
 * entries after it back instead of leaving a tombstone, so probes stay short however many orders come and go.
 * The table doubles only when the number of open orders reaches a new high and never shrinks, so after that
 * high nothing here allocates.
 *
 * <p>Engine thread only. Iteration order is never exposed: the book's queues are the order of everything.
 */
class OpenOrderIndex {

    static final int INITIAL_CAPACITY = 1_024;

    private Order[] table;
    private int mask;
    private int size;

    OpenOrderIndex() {
        this(INITIAL_CAPACITY);
    }

    /** @param capacity a power of two, at least 2 */
    OpenOrderIndex(int capacity) {
        if (capacity < 2 || Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two, at least 2, got " + capacity);
        }
        table = new Order[capacity];
        mask = capacity - 1;
    }

    /** The open order of {@code participantId} with this id, or null. */
    Order get(long participantId, long orderId) {
        return table[slot(participantId, orderId)];
    }

    /** Adds {@code order} under its own participant and id; false, changing nothing, when that key is taken. */
    boolean add(Order order) {
        int at = slot(order.getParticipantID(), order.getOrderID());
        if (table[at] != null) return false;
        table[at] = order;
        if (++size > table.length >> 1) grow();
        return true;
    }

    /** Removes and returns the open order of {@code participantId} with this id; null when there is none. */
    Order remove(long participantId, long orderId) {
        int hole = slot(participantId, orderId);
        Order removed = table[hole];
        if (removed == null) return null;
        size--;
        // Every entry of the run after the hole moves into it unless its home lies cyclically in (hole, at],
        // where a probe from its home would no longer pass the hole.
        int at = hole;
        while (true) {
            at = (at + 1) & mask;
            Order next = table[at];
            if (next == null) break;
            int home = home(next.getParticipantID(), next.getOrderID());
            if (((at - home) & mask) >= ((at - hole) & mask)) {
                table[hole] = next;
                hole = at;
            }
        }
        table[hole] = null;
        return removed;
    }

    boolean isEmpty() {
        return size == 0;
    }

    int size() {
        return size;
    }

    /** Where the key is, or the empty slot where it would go. There always is one: the table is at most half full. */
    private int slot(long participantId, long orderId) {
        int at = home(participantId, orderId);
        Order o;
        while ((o = table[at]) != null && (o.getOrderID() != orderId || o.getParticipantID() != participantId)) {
            at = (at + 1) & mask;
        }
        return at;
    }

    /** Client order ids run in sequences and blocks, so both keys are mixed over the whole word first. */
    private int home(long participantId, long orderId) {
        long h = (orderId ^ (participantId * 0x9E3779B97F4A7C15L)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 32)) * 0x94D049BB133111EBL;
        return (int) (h ^ (h >>> 29)) & mask;
    }

    private void grow() {
        Order[] old = table;
        table = new Order[old.length << 1];
        mask = table.length - 1;
        for (Order o : old) {
            if (o != null) table[slot(o.getParticipantID(), o.getOrderID())] = o;
        }
    }
}
