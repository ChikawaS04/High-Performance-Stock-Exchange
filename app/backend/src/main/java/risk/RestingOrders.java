package risk;

/**
 * Resting reservations by (participant, ClOrdID). The scheme of {@code engine.OpenOrderIndex}: open addressing with
 * linear probing, removal by shifting back, doubling only at a new high, so nothing is boxed and a steady state
 * allocates nothing. Stage thread only.
 */
final class RestingOrders {

    private Reservation[] table = new Reservation[1_024];
    private int mask = table.length - 1;
    private int size;

    Reservation get(long participantId, long orderId) {
        return table[slot(participantId, orderId)];
    }

    /** False, changing nothing, when the key is taken. */
    boolean add(Reservation r) {
        int at = slot(r.owner.participantId, r.orderId);
        if (table[at] != null) return false;
        table[at] = r;
        if (++size > table.length >> 1) grow();
        return true;
    }

    void remove(Reservation r) {
        int hole = slot(r.owner.participantId, r.orderId);
        if (table[hole] != r) return;
        size--;
        int at = hole;
        while (true) {
            at = (at + 1) & mask;
            Reservation next = table[at];
            if (next == null) break;
            int home = home(next.owner.participantId, next.orderId);
            if (((at - home) & mask) >= ((at - hole) & mask)) {
                table[hole] = next;
                hole = at;
            }
        }
        table[hole] = null;
    }

    /** Calls {@code each} for every resting order: a walk of the whole table, for a request and never for a command. */
    void forEach(java.util.function.Consumer<Reservation> each) {
        for (Reservation r : table) {
            if (r != null) each.accept(r);
        }
    }

    int size() {
        return size;
    }

    private int slot(long participantId, long orderId) {
        int at = home(participantId, orderId);
        Reservation r;
        while ((r = table[at]) != null && (r.orderId != orderId || r.owner.participantId != participantId)) {
            at = (at + 1) & mask;
        }
        return at;
    }

    private int home(long participantId, long orderId) {
        long h = (orderId ^ (participantId * 0x9E3779B97F4A7C15L)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 32)) * 0x94D049BB133111EBL;
        return (int) (h ^ (h >>> 29)) & mask;
    }

    private void grow() {
        Reservation[] old = table;
        table = new Reservation[old.length << 1];
        mask = table.length - 1;
        for (Reservation r : old) {
            if (r != null) table[slot(r.owner.participantId, r.orderId)] = r;
        }
    }
}
