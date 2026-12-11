package publisher;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Test support for P23-2: a minimal L3 client as D8 describes it. It applies an {@code L3_SNAPSHOT}, then
 * every {@code L3} event with a higher seq, skipping those at or below the last applied seq and counting
 * any gap. Keeps the book as levels best first with orders in queue order.
 */
public final class L3Client {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final TreeMap<Long, LinkedHashMap<Long, Long>> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Long, LinkedHashMap<Long, Long>> asks = new TreeMap<>();
    private final Map<Long, long[]> where = new LinkedHashMap<>();   // ref -> {side 0/1, price}
    private boolean synced;
    private long seq;
    private long lastExecSeq;
    private int gaps;
    private int applied;
    private int duplicates;
    private final List<JsonNode> notices = new ArrayList<>();

    /** Applies one server frame; returns its type. */
    public String onFrame(String text) {
        JsonNode n;
        try {
            n = MAPPER.readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(text, e);
        }
        String type = n.path("type").asText();
        switch (type) {
            case "L3_SNAPSHOT" -> snapshot(n);
            case "L3" -> event(n);
            case "L3_DROPPED", "L3_REJECTED" -> notices.add(n);
            default -> { }
        }
        return type;
    }

    private void snapshot(JsonNode n) {
        bids.clear();
        asks.clear();
        where.clear();
        load(n.get("bids"), bids, 0);
        load(n.get("asks"), asks, 1);
        seq = n.get("seq").asLong();
        lastExecSeq = n.get("execSeq").asLong();
        synced = true;
    }

    private void load(JsonNode side, TreeMap<Long, LinkedHashMap<Long, Long>> levels, int s) {
        for (JsonNode level : side) {
            long price = level.get(0).asLong();
            LinkedHashMap<Long, Long> orders = new LinkedHashMap<>();
            for (JsonNode o : level.get(1)) {
                orders.put(o.get(0).asLong(), o.get(1).asLong());
                where.put(o.get(0).asLong(), new long[] {s, price});
            }
            levels.put(price, orders);
        }
    }

    private void event(JsonNode n) {
        if (!synced) return;
        long s = n.get("seq").asLong();
        if (s <= seq) {
            duplicates++;
            return;
        }
        if (s != seq + 1) gaps++;
        seq = s;
        lastExecSeq = n.get("execSeq").asLong();
        long ref = n.get("ref").asLong();
        long price = n.get("price").asLong();
        long qty = n.get("qty").asLong();
        int side = "BUY".equals(n.get("side").asText()) ? 0 : 1;
        TreeMap<Long, LinkedHashMap<Long, Long>> levels = side == 0 ? bids : asks;
        switch (n.get("event").asText()) {
            case "ADD" -> {
                levels.computeIfAbsent(price, p -> new LinkedHashMap<>()).put(ref, qty);
                where.put(ref, new long[] {side, price});
            }
            case "EXECUTE" -> {
                LinkedHashMap<Long, Long> level = levels.get(price);
                long left = level.get(ref) - qty;
                if (left == 0) remove(levels, level, ref, price); else level.put(ref, left);
            }
            case "DELETE" -> remove(levels, levels.get(price), ref, price);
            default -> throw new IllegalStateException("unexpected event " + n);
        }
        applied++;
    }

    private void remove(TreeMap<Long, LinkedHashMap<Long, Long>> levels, LinkedHashMap<Long, Long> level, long ref,
                        long price) {
        level.remove(ref);
        where.remove(ref);
        if (level.isEmpty()) levels.remove(price);
    }

    /** {price, total} per level, best first. */
    public List<long[]> levels(boolean bidSide) {
        List<long[]> out = new ArrayList<>();
        for (Map.Entry<Long, LinkedHashMap<Long, Long>> e : (bidSide ? bids : asks).entrySet()) {
            long total = 0;
            for (long q : e.getValue().values()) total += q;
            out.add(new long[] {e.getKey(), total});
        }
        return out;
    }

    /** The whole book as text: levels best first, orders in queue order. Equal books give equal text. */
    public String describe() {
        return "bids=" + bids + " asks=" + asks;
    }

    public boolean synced()      { return synced; }
    public long seq()            { return seq; }
    public long lastExecSeq()    { return lastExecSeq; }
    public int gaps()            { return gaps; }
    public int applied()         { return applied; }
    public int duplicates()      { return duplicates; }
    public List<JsonNode> notices() { return notices; }
    public int orderCount()      { return where.size(); }
}
