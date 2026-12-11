package engine;

import event.L3EventType;
import model.Side;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Test-only reference model of an L3 book (P23-1): applies ADD, EXECUTE, DELETE and RESET exactly as
 * D4 defines them and fails on any event that a correct stream could not contain. Not the P23-2
 * builder; it exists so the engine's events can be checked against the engine's own L2.
 *
 * <p>The rules: ADD needs a reference not in the book and appends it at the back of its level;
 * EXECUTE takes size from a resting reference, and at displayed size 0 the order leaves its level;
 * DELETE removes a resting reference and must name its whole displayed size; RESET empties the book.
 */
final class L3Book {

    private record Entry(Side side, long price, long qty) { }

    private final Map<Long, Entry> byRef = new HashMap<>();
    private final TreeMap<Long, LinkedHashMap<Long, Long>> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Long, LinkedHashMap<Long, Long>> asks = new TreeMap<>();

    void apply(L3Rings.L3 e) {
        apply(e.type(), e.ref(), e.side(), e.price(), e.qty());
    }

    void apply(L3EventType type, long ref, Side side, long price, long qty) {
        switch (type) {
            case RESET -> {
                byRef.clear();
                bids.clear();
                asks.clear();
            }
            case ADD -> {
                if (byRef.containsKey(ref)) throw new AssertionError("ADD of resting ref " + ref);
                if (qty <= 0) throw new AssertionError("ADD of ref " + ref + " with size " + qty);
                byRef.put(ref, new Entry(side, price, qty));
                book(side).computeIfAbsent(price, k -> new LinkedHashMap<>()).put(ref, qty);
            }
            case EXECUTE -> {
                Entry entry = resting(ref, type);
                check(entry, side, price, ref);
                if (qty <= 0 || qty > entry.qty) {
                    throw new AssertionError("EXECUTE of " + qty + " against ref " + ref + " showing " + entry.qty);
                }
                long left = entry.qty - qty;
                if (left == 0) {
                    remove(ref, entry);
                } else {
                    byRef.put(ref, new Entry(entry.side, entry.price, left));
                    book(entry.side).get(entry.price).put(ref, left);   // keeps its place in the queue
                }
            }
            case DELETE -> {
                Entry entry = resting(ref, type);
                check(entry, side, price, ref);
                if (qty != entry.qty) {
                    throw new AssertionError("DELETE of ref " + ref + " names " + qty + ", it shows " + entry.qty);
                }
                remove(ref, entry);
            }
        }
    }

    /** Levels of one side, best first, as [price, total displayed size]. */
    List<long[]> levels(Side side) {
        List<long[]> out = new ArrayList<>();
        for (Map.Entry<Long, LinkedHashMap<Long, Long>> level : book(side).entrySet()) {
            long total = 0;
            for (long q : level.getValue().values()) total += q;
            out.add(new long[] {level.getKey(), total});
        }
        return out;
    }

    /** The references queued at one price, front first; empty if the level is absent. */
    List<Long> queue(Side side, long price) {
        LinkedHashMap<Long, Long> level = book(side).get(price);
        return (level == null) ? Collections.emptyList() : new ArrayList<>(level.keySet());
    }

    /** Every resting reference with its side, price and size, in queue order (bids best first, then asks). */
    List<String> describe() {
        List<String> out = new ArrayList<>();
        for (Side side : new Side[] {Side.BUY, Side.SELL}) {
            for (Map.Entry<Long, LinkedHashMap<Long, Long>> level : book(side).entrySet()) {
                for (Map.Entry<Long, Long> order : level.getValue().entrySet()) {
                    out.add(side + " " + level.getKey() + " ref=" + order.getKey() + " qty=" + order.getValue());
                }
            }
        }
        return out;
    }

    int size() {
        return byRef.size();
    }

    private Entry resting(long ref, L3EventType type) {
        Entry entry = byRef.get(ref);
        if (entry == null) throw new AssertionError(type + " of ref " + ref + ", which is not resting");
        return entry;
    }

    private static void check(Entry entry, Side side, long price, long ref) {
        if (entry.side != side || entry.price != price) {
            throw new AssertionError("ref " + ref + " rests " + entry.side + " " + entry.price
                    + ", event names " + side + " " + price);
        }
    }

    private void remove(long ref, Entry entry) {
        byRef.remove(ref);
        TreeMap<Long, LinkedHashMap<Long, Long>> book = book(entry.side);
        LinkedHashMap<Long, Long> level = book.get(entry.price);
        level.remove(ref);
        if (level.isEmpty()) book.remove(entry.price);
    }

    private TreeMap<Long, LinkedHashMap<Long, Long>> book(Side side) {
        return (side == Side.BUY) ? bids : asks;
    }
}
