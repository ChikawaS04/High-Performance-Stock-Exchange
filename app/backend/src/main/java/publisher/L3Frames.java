package publisher;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.core.util.ByteArrayBuilder;
import event.L3Event;
import market.L3Book;
import model.Side;

import java.io.IOException;
import java.util.Collection;

/**
 * The L3 wire frames (P23-2, D7), as UTF-8 JSON bytes. No owner, ClOrdID, participant or firm ever
 * appears in any of them (D1): an order is named only by its signed public reference.
 *
 * <pre>
 * {"type":"L3_SNAPSHOT","seq":N,"execSeq":E,"businessDate":D,"timestamp":T,
 *  "bids":[[price,[[ref,qty],...]],...],"asks":[[price,[[ref,qty],...]],...]}
 * {"type":"L3","seq":N,"event":"ADD"|"EXECUTE"|"DELETE","ref":R,"side":"BUY"|"SELL","price":P,"qty":Q,
 *  "tradeId":T,"execSeq":E,"timestamp":T}
 * {"type":"L3_DROPPED","reason":"SLOW"|"UNAVAILABLE"|"RESET","seq":N}
 * {"type":"L3_REJECTED","reason":"INTERVAL"|"UNAVAILABLE","retryAfterMs":M}
 * </pre>
 *
 * Every key is always present. Levels are best first on both sides and the orders of a level are in
 * queue order. On an event, {@code qty} is the displayed size for ADD, the executed size for EXECUTE and
 * the size removed for DELETE; {@code tradeId} is -1 unless EXECUTE. RESET is never encoded.
 *
 * <p>Not thread-safe: one instance per thread. The L3 builder's instance reuses one output buffer.
 * Boundary code: the bytes returned are a new array per frame (SRS §5.1).
 */
public final class L3Frames {

    private static final JsonFactory FACTORY = JsonFactory.builder()
            .disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
            .build();

    private final ByteArrayBuilder out = new ByteArrayBuilder(512);

    /** The event frame for {@code e} at L3 seq {@code seq}. */
    public byte[] event(L3Event e, long seq) {
        try (JsonGenerator g = start()) {
            g.writeStringField("type", "L3");
            g.writeNumberField("seq", seq);
            g.writeStringField("event", e.type.name());
            g.writeNumberField("ref", e.ref);
            g.writeStringField("side", e.side == null ? null : e.side.name());
            g.writeNumberField("price", e.price);
            g.writeNumberField("qty", e.qty);
            g.writeNumberField("tradeId", e.tradeId);
            g.writeNumberField("execSeq", e.execSeq);
            g.writeNumberField("timestamp", e.timestamp);
            g.writeEndObject();
        } catch (IOException ex) {
            throw new IllegalStateException("L3 frame encoding failed", ex);
        }
        return finish();
    }

    /** The join snapshot: the book after L3 seq {@code seq}, tagged with that event's fields. */
    public byte[] snapshot(L3Book book, long seq, long execSeq, int businessDate, long timestamp) {
        try (JsonGenerator g = start()) {
            g.writeStringField("type", "L3_SNAPSHOT");
            g.writeNumberField("seq", seq);
            g.writeNumberField("execSeq", execSeq);
            g.writeNumberField("businessDate", businessDate);
            g.writeNumberField("timestamp", timestamp);
            writeSide(g, "bids", book.sideLevels(Side.BUY));
            writeSide(g, "asks", book.sideLevels(Side.SELL));
            g.writeEndObject();
        } catch (IOException ex) {
            throw new IllegalStateException("L3 snapshot encoding failed", ex);
        }
        return finish();
    }

    /** The notice that this channel's L3 subscription has ended; {@code seq} is the last L3 seq sent to it. */
    public byte[] dropped(String reason, long seq) {
        try (JsonGenerator g = start()) {
            g.writeStringField("type", "L3_DROPPED");
            g.writeStringField("reason", reason);
            g.writeNumberField("seq", seq);
            g.writeEndObject();
        } catch (IOException ex) {
            throw new IllegalStateException("L3 notice encoding failed", ex);
        }
        return finish();
    }

    /** The answer to an L3_SUBSCRIBE that was not served. */
    public byte[] rejected(String reason, long retryAfterMs) {
        try (JsonGenerator g = start()) {
            g.writeStringField("type", "L3_REJECTED");
            g.writeStringField("reason", reason);
            g.writeNumberField("retryAfterMs", retryAfterMs);
            g.writeEndObject();
        } catch (IOException ex) {
            throw new IllegalStateException("L3 notice encoding failed", ex);
        }
        return finish();
    }

    private static void writeSide(JsonGenerator g, String name, Collection<L3Book.Level> levels) throws IOException {
        g.writeArrayFieldStart(name);
        for (L3Book.Level level : levels) {
            g.writeStartArray();
            g.writeNumber(level.price());
            g.writeStartArray();
            for (L3Book.Entry o : level.orders()) {
                g.writeStartArray();
                g.writeNumber(o.ref());
                g.writeNumber(o.qty());
                g.writeEndArray();
            }
            g.writeEndArray();
            g.writeEndArray();
        }
        g.writeEndArray();
    }

    private JsonGenerator start() throws IOException {
        out.reset();
        JsonGenerator g = FACTORY.createGenerator(out);
        g.writeStartObject();
        return g;
    }

    private byte[] finish() {
        return out.toByteArray();
    }
}
