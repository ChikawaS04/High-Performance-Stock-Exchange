package net;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * How a client of the venue reads its stream since P24-4, as a working example for the tests (and for the bots'
 * change in P24-10):
 * <ul>
 *   <li>On one connection frames come in seq order, and a missing seq is an event that is not this client's.
 *       Nothing is buffered and nothing is asked for.</li>
 *   <li>After a reconnect it asks for a RESEND from the last seq it applied, <em>that seq included</em>: a fill is two
 *       frames of one seq, and the connection may have ended between them. Live frames wait until RESEND_COMPLETE,
 *       then everything is applied in seq order.</li>
 *   <li>A frame is a duplicate only when its type <em>and</em> its seq have been applied.</li>
 *   <li>The remaining quantity of a resting order is the client's own to keep: a fill against it says how much was
 *       traded, not what is left.</li>
 * </ul>
 * Confined to one thread, or guarded by the caller.
 */
public final class ReferenceClient {

    private record Key(String type, long seq) {
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final Set<Key> applied = new HashSet<>();
    private final List<JsonNode> held = new ArrayList<>();
    /** Order id to leaves quantity, for the orders that rest. */
    private final Map<Long, Long> open = new TreeMap<>();
    private final List<String> history = new ArrayList<>();
    private final List<Long> trades = new ArrayList<>();
    private boolean resyncing;
    private long lastSeq;
    private long ignoreThrough;

    /** Starts from {@code GET /api/orders/open}: its orders, and only the events after its seq. */
    public void startFrom(JsonNode openOrders) {
        ignoreThrough = openOrders.path("asOfOutboundSeq").asLong();
        for (JsonNode o : openOrders.path("orders")) {
            open.put(o.path("orderId").asLong(), o.path("remainingQuantity").asLong());
        }
    }

    /** A new connection: hold what comes until the RESEND this returns has completed. */
    public String reconnected() {
        resyncing = true;
        held.clear();
        return "{\"type\":\"RESEND\",\"fromSeq\":" + Math.max(1, lastSeq) + "}";
    }

    public void onFrame(String json) {
        JsonNode f;
        try {
            f = mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new AssertionError(json, e);
        }
        switch (f.path("type").asText()) {
            case "TRADE", "EXEC", "SESSION" -> {
                if (f.path("seq").isMissingNode()) return;   // a refusal to this client alone; not a venue event
                if (resyncing) held.add(f);
                else apply(f);
            }
            case "RESEND_COMPLETE" -> {
                resyncing = false;
                // Stable: a fill's TRADE stays before its EXEC.
                held.sort(Comparator.comparingLong(x -> x.path("seq").asLong()));
                held.forEach(this::apply);
                held.clear();
                // Everything up to toSeq has been read for this client: what is missing is not its own.
                lastSeq = Math.max(lastSeq, f.path("toSeq").asLong());
            }
            case "RESEND_REJECTED" -> throw new AssertionError("the resend was refused: " + json);
            default -> { }
        }
    }

    private void apply(JsonNode f) {
        String type = f.path("type").asText();
        long seq = f.path("seq").asLong();
        if (!applied.add(new Key(type, seq))) return;
        lastSeq = Math.max(lastSeq, seq);
        if (type.equals("TRADE")) trades.add(f.path("tradeId").asLong());
        if (!type.equals("EXEC") || seq <= ignoreThrough) return;
        long orderId = f.path("orderId").asLong();
        long remaining = f.path("remainingQuantity").asLong();
        switch (f.path("execType").asText()) {
            case "ORDER_ACCEPTED" -> {
                open.put(orderId, remaining);
                history.add(orderId + " ACCEPTED " + remaining);
            }
            case "ORDER_CANCELLED", "ORDER_EXPIRED" -> {
                open.remove(orderId);
                history.add(orderId + " DONE");
            }
            case "ORDER_FILLED", "ORDER_PARTIALLY_FILLED" -> {
                long passive = f.path("passiveOrderId").asLong();
                if (orderId != -1) leaves(orderId, remaining);
                if (passive != -1) {
                    Long before = open.get(passive);
                    if (before == null) throw new AssertionError("a fill of an order this client does not have: " + f);
                    leaves(passive, before - f.path("filledQuantity").asLong());
                }
            }
            default -> { }   // a reject changes no resting order
        }
    }

    private void leaves(long orderId, long quantity) {
        if (quantity == 0) open.remove(orderId);
        else if (open.containsKey(orderId)) open.put(orderId, quantity);
        history.add(orderId + (quantity == 0 ? " FILLED" : " LEAVES " + quantity));
    }

    /** Order id to leaves quantity. */
    public Map<Long, Long> open() {
        return new TreeMap<>(open);
    }

    /** What happened to this client's orders, one line for each change. */
    public List<String> history() {
        return List.copyOf(history);
    }

    /** The trade ids of the tape, in order. */
    public List<Long> trades() {
        return List.copyOf(trades);
    }

    public long lastSeq() {
        return lastSeq;
    }
}
