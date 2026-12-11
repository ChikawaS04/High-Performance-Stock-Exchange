package market;

import event.L3Event;
import event.L3EventType;
import model.Side;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * The market-by-order (L3) book the L3 builder keeps (P23-2, D6): every displayed resting order by its
 * public reference, in queue order at its price, on both sides. Pure: no thread, no Netty, no sequence
 * (the builder owns the L3 seq). Confined to the builder's thread.
 *
 * <p>Rules (P23-0 decision 1): ADD joins the back of its level (an iceberg refresh re-adds the same
 * reference, after its EXECUTE to 0 removed it); EXECUTE takes the executed size off, and an order at
 * displayed size 0 leaves its level; DELETE removes an order cancelled with the size it still showed;
 * RESET empties the book. A level with no orders is removed.
 *
 * <p>Anything the engine cannot produce (an unknown reference, a reference added twice, a side or price
 * that does not match, an execution larger than the order, a delete of a different size) throws
 * {@link IllegalStateException}: the book and the engine have diverged, and the builder stops serving L3.
 */
public final class L3Book {

    /** One displayed order. {@code qty} is its displayed size now. */
    public static final class Entry {
        private final long ref;
        private final Side side;
        private final long price;
        private long qty;

        Entry(long ref, Side side, long price, long qty) {
            this.ref = ref;
            this.side = side;
            this.price = price;
            this.qty = qty;
        }

        public long ref()   { return ref; }
        public Side side()  { return side; }
        public long price() { return price; }
        public long qty()   { return qty; }
    }

    /** One price level: its orders in queue order (first in queue first) and their total. */
    public static final class Level {
        private final long price;
        private final LinkedHashMap<Long, Entry> orders = new LinkedHashMap<>();
        private long total;

        Level(long price) {
            this.price = price;
        }

        public long price()      { return price; }
        public long total()      { return total; }
        public int orderCount()  { return orders.size(); }

        /** The orders in queue order. Read-only view; valid until the next change. */
        public Collection<Entry> orders() {
            return Collections.unmodifiableCollection(orders.values());
        }
    }

    private final Map<Long, Entry> byRef = new HashMap<>();
    /** Best first: highest bid first. */
    private final TreeMap<Long, Level> bids = new TreeMap<>(Comparator.reverseOrder());
    /** Best first: lowest ask first. */
    private final TreeMap<Long, Level> asks = new TreeMap<>();

    /** Applies one L3 event from the ring. */
    public void apply(L3Event e) {
        apply(e.type, e.ref, e.side, e.price, e.qty);
    }

    /** Applies one change; {@code qty} as {@link L3Event#qty} defines it. */
    public void apply(L3EventType type, long ref, Side side, long price, long qty) {
        switch (type) {
            case ADD     -> add(ref, side, price, qty);
            case EXECUTE -> execute(ref, side, price, qty);
            case DELETE  -> delete(ref, side, price, qty);
            case RESET   -> clear();
            default      -> throw new IllegalStateException("Unknown L3 event type " + type);
        }
    }

    public void add(long ref, Side side, long price, long qty) {
        if (side == null) throw new IllegalStateException("ADD " + ref + " has no side");
        if (qty <= 0) throw new IllegalStateException("ADD " + ref + " with size " + qty);
        if (byRef.containsKey(ref)) throw new IllegalStateException("ADD " + ref + ": already in the book");
        Entry entry = new Entry(ref, side, price, qty);
        byRef.put(ref, entry);
        Level level = levels(side).computeIfAbsent(price, Level::new);
        level.orders.put(ref, entry);
        level.total += qty;
    }

    public void execute(long ref, Side side, long price, long qty) {
        Entry entry = existing("EXECUTE", ref, side, price);
        if (qty <= 0 || qty > entry.qty) {
            throw new IllegalStateException("EXECUTE " + ref + " of " + qty + " against displayed " + entry.qty);
        }
        Level level = levels(side).get(price);
        entry.qty -= qty;
        level.total -= qty;
        if (entry.qty == 0) {
            remove(entry, level);
        }
    }

    public void delete(long ref, Side side, long price, long qty) {
        Entry entry = existing("DELETE", ref, side, price);
        if (qty != entry.qty) {
            throw new IllegalStateException("DELETE " + ref + " of " + qty + " but it shows " + entry.qty);
        }
        Level level = levels(side).get(price);
        level.total -= entry.qty;
        remove(entry, level);
    }

    /** Empties the book (RESET). */
    public void clear() {
        byRef.clear();
        bids.clear();
        asks.clear();
    }

    /** The levels of one side, best first. Read-only view; valid until the next change. */
    public Collection<Level> sideLevels(Side side) {
        return Collections.unmodifiableCollection(levels(side).values());
    }

    /** The bids, best (highest) first. */
    public Collection<Level> bidLevels() {
        return sideLevels(Side.BUY);
    }

    /** The asks, best (lowest) first. */
    public Collection<Level> askLevels() {
        return sideLevels(Side.SELL);
    }

    /** The displayed total at a price, 0 if there is no level there. */
    public long size(Side side, long price) {
        Level level = levels(side).get(price);
        return level == null ? 0L : level.total;
    }

    /** The order with this reference, or null. */
    public Entry order(long ref) {
        return byRef.get(ref);
    }

    public int orderCount() {
        return byRef.size();
    }

    public int levelCount(Side side) {
        return levels(side).size();
    }

    private TreeMap<Long, Level> levels(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    private Entry existing(String what, long ref, Side side, long price) {
        Entry entry = byRef.get(ref);
        if (entry == null) throw new IllegalStateException(what + " " + ref + ": not in the book");
        if (entry.side != side || entry.price != price) {
            throw new IllegalStateException(what + " " + ref + " at " + side + " " + price + " but it rests at "
                    + entry.side + " " + entry.price);
        }
        return entry;
    }

    private void remove(Entry entry, Level level) {
        byRef.remove(entry.ref);
        level.orders.remove(entry.ref);
        if (level.orders.isEmpty()) {
            levels(entry.side).remove(level.price);
        }
    }
}
