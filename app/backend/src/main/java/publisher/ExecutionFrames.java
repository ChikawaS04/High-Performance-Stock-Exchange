package publisher;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import event.ExecutionEvent;
import event.ExecutionEventType;

/**
 * The one serializer of an {@link ExecutionEvent} into its JSON wire frames (SRS §3.6). The live
 * {@link WebSocketPublisher} and RESEND both use it, so a resent frame is byte-identical to the
 * original, seq included. Session events become SESSION frames here (D5, P15-8), so resend
 * carries them too. An ACCEPTED also carries {@code ref}, the order's public L3 reference (P23-2, D3).
 *
 * <p><b>Who sees what (P24-4, D9).</b> One event becomes at most one public frame, for everybody
 * ({@link #publicJson}), and one EXEC per participant concerned ({@link #execJson}):
 * <ul>
 *   <li>a session event: SESSION, public;</li>
 *   <li>a fill: TRADE, public and naming nobody, then an EXEC for each side's participant;</li>
 *   <li>anything else: an EXEC for its owner only.</li>
 * </ul>
 * An event that names no participant (a reject for want of one) has no EXEC for anyone. A fill's TRADE and
 * EXEC carry the same seq, so a client that removes duplicates does it by frame type and seq, never by seq alone.
 *
 * Boundary code: allocation per frame is fine (SRS §5.1). Thread-safe: {@link ObjectMapper} is,
 * and nothing else is shared.
 */
public final class ExecutionFrames {

    /** A field this frame's reader has no business with, or that does not apply. */
    private static final long NA = -1L;

    private final ObjectMapper mapper;

    public ExecutionFrames() {
        this(new ObjectMapper());
    }

    public ExecutionFrames(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** Whether {@code e} is a trade, the one event with both a public frame and owners' frames. */
    public static boolean isFill(ExecutionEvent e) {
        return e.eventType == ExecutionEventType.ORDER_FILLED
                || e.eventType == ExecutionEventType.ORDER_PARTIALLY_FILLED;
    }

    /** The frame everybody gets for {@code e}: SESSION, or TRADE for a fill; null when there is none. */
    public String publicJson(ExecutionEvent e) {
        if (isFill(e)) return tradeJson(e);
        return isSession(e) ? sessionJson(e) : null;
    }

    /**
     * The EXEC frame {@code participantId} gets for {@code e}, or null when the event does not concern it (a
     * session event concerns nobody in particular). Both sides of a trade belonging to one participant get one
     * frame with every field, as before P24-4. That is every fill while all channels act for the house.
     */
    public String execJson(ExecutionEvent e, long participantId) {
        if (participantId <= 0 || isSession(e)) return null;
        if (!isFill(e)) {
            return e.ownerParticipantId == participantId ? toJson(e) : null;
        }
        boolean aggressor = e.aggressorParticipantId == participantId;
        boolean passive = e.passiveParticipantId == participantId;
        if (aggressor && passive) return toJson(e);
        if (aggressor) return aggressorJson(e);
        return passive ? passiveJson(e) : null;
    }

    private static boolean isSession(ExecutionEvent e) {
        return e.eventType == ExecutionEventType.SESSION_OPENED || e.eventType == ExecutionEventType.SESSION_CLOSED;
    }

    /**
     * {@code {"type":"TRADE","seq","tradeId","price","quantity","aggressorSide","timestamp"}}: the tape's print
     * (P24-4). It never names an owner, an order id or a client order id.
     */
    private String tradeJson(ExecutionEvent e) {
        ObjectNode n = mapper.createObjectNode();
        n.put("type", "TRADE");
        n.put("seq", e.seq);
        n.put("tradeId", e.tradeId);
        n.put("price", e.price);
        n.put("quantity", e.filledQuantity);
        n.put("aggressorSide", e.aggressorSide == null ? null : e.aggressorSide.name());
        n.put("timestamp", e.timestamp);
        return write(n);
    }

    /** The aggressor's EXEC of a fill against another participant, which it must not identify. */
    private String aggressorJson(ExecutionEvent e) {
        return execJson(e, e.eventType, e.orderId, e.remainingQuantity, e.aggressorOrderId, NA,
                e.aggressorParticipantId, NA);
    }

    /**
     * The resting order's EXEC of a fill against another participant. Built only when the two owners differ, so
     * never while every channel acts for the house (AUTH_ENFORCED=false).
     *
     * <p>The recorded event has the aggressor's remaining quantity and not this order's, and its type says
     * whether the aggressor completed. Neither is this participant's to see: the type is always
     * ORDER_PARTIALLY_FILLED and the remaining quantity -1, and the client derives both from its own leaves
     * quantity, as it always has for a resting order.
     */
    private String passiveJson(ExecutionEvent e) {
        return execJson(e, ExecutionEventType.ORDER_PARTIALLY_FILLED, NA, NA, NA, e.passiveOrderId,
                NA, e.passiveParticipantId);
    }

    /**
     * The whole event as one wire frame, whoever it concerns: a SESSION frame for SESSION_OPENED and SESSION_CLOSED (D5,
     * SRS §3.6), an EXEC frame for every other type. No session event ever becomes an EXEC frame.
     */
    public String toJson(ExecutionEvent e) {
        if (isSession(e)) {
            return sessionJson(e);
        }
        return execJson(e, e.eventType, e.orderId, e.remainingQuantity, e.aggressorOrderId, e.passiveOrderId,
                e.aggressorParticipantId, e.passiveParticipantId);
    }

    /** An EXEC frame of {@code e} with the fields that can belong to the other side of a trade given by the caller. */
    private String execJson(ExecutionEvent e, ExecutionEventType type, long orderId, long remainingQuantity,
                            long aggressorOrderId, long passiveOrderId, long aggressorParticipantId,
                            long passiveParticipantId) {
        ObjectNode n = mapper.createObjectNode();
        n.put("type", "EXEC");
        n.put("seq", e.seq);
        n.put("execType", type.name());
        n.put("orderId", orderId);
        n.put("tradeId", e.tradeId);
        n.put("price", e.price);
        n.put("filledQuantity", e.filledQuantity);
        n.put("remainingQuantity", remainingQuantity);
        n.put("aggressorOrderId", aggressorOrderId);
        n.put("passiveOrderId", passiveOrderId);
        // D4: fills name the aggressor's side and both participants; null and -1 otherwise.
        // An ACCEPTED names the resting order's side under "side" instead, so "aggressorSide" keeps
        // meaning the aggressor on the wire and another participant can place the order in the book.
        boolean accepted = e.eventType == ExecutionEventType.ORDER_ACCEPTED;
        n.put("aggressorSide", (accepted || e.aggressorSide == null) ? null : e.aggressorSide.name());
        if (accepted) {
            n.put("side", (e.aggressorSide == null) ? null : e.aggressorSide.name());
            // P23-2 (D3): the order's public L3 reference, the inbound seq of its NEW. From the event's
            // commandSeq, which the recording keeps, so a resent ACCEPTED carries the same bytes. -1 when
            // the event has none (a recording from before schema version 1, or an unjournaled engine).
            n.put("ref", e.commandSeq);
        }
        n.put("aggressorParticipantId", aggressorParticipantId);
        n.put("passiveParticipantId", passiveParticipantId);
        n.put("timestamp", e.timestamp);
        return write(n);
    }

    /**
     * The answer to a NEW the gateway refused before sequencing (P16-8, the disk guard's hard stop): an EXEC
     * ORDER_REJECTED shaped exactly like the engine's reject of a NEW (every other field the -1 NA value),
     * with no {@code seq}, because it is not a venue event: it is never recorded, RESEND never returns it,
     * and it goes only to the client that sent the NEW. Both the terminal and the bots treat {@code seq} as
     * optional and apply such a frame as it is.
     */
    public String refusalJson(long orderId, long timestamp) {
        return refusalJson(orderId, timestamp, null);
    }

    /**
     * As {@link #refusalJson(long, long)}, with the reason a pre-trade check refused the order (P24-5) as the last
     * field, {@code "reason"}. Null writes no such field, which is the hard stop's frame.
     */
    public String refusalJson(long orderId, long timestamp, String reason) {
        ObjectNode n = mapper.createObjectNode();
        n.put("type", "EXEC");
        n.put("execType", ExecutionEventType.ORDER_REJECTED.name());
        n.put("orderId", orderId);
        n.put("tradeId", -1L);
        n.put("price", -1L);
        n.put("filledQuantity", -1L);
        n.put("remainingQuantity", -1L);
        n.put("aggressorOrderId", -1L);
        n.put("passiveOrderId", -1L);
        n.putNull("aggressorSide");
        n.put("aggressorParticipantId", -1L);
        n.put("passiveParticipantId", -1L);
        n.put("timestamp", timestamp);
        if (reason != null) n.put("reason", reason);
        return write(n);
    }

    /** {@code {"type":"SESSION","seq":N,"state":"OPEN"|"CLOSED","businessDate":D,"timestamp":T}} (SRS §3.6). */
    private String sessionJson(ExecutionEvent e) {
        ObjectNode n = mapper.createObjectNode();
        n.put("type", "SESSION");
        n.put("seq", e.seq);
        n.put("state", e.eventType == ExecutionEventType.SESSION_OPENED ? "OPEN" : "CLOSED");
        n.put("businessDate", e.businessDate);
        n.put("timestamp", e.timestamp);
        return write(n);
    }

    private String write(ObjectNode n) {
        try {
            return mapper.writeValueAsString(n);
        } catch (JsonProcessingException ex) {
            // Serializing a plain in-memory node tree effectively never fails.
            throw new IllegalStateException("JSON serialization failed", ex);
        }
    }
}
