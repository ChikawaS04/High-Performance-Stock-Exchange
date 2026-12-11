package recovery;

import codec.snapshot.MessageHeaderEncoder;
import codec.snapshot.RestingOrderEncoder;
import engine.MatchingEngine;
import engine.MatchingEngineHandler;
import event.OutboundPipeline;
import model.OrdType;
import model.Order;
import model.Prices;
import model.Side;
import model.TimeInForce;
import org.agrona.ExpandableDirectByteBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The public reference in snapshots (P23-1, D2, amendment g): schema 3 carries every order's
 * reference through a round trip, and a schema 2 snapshot decodes with stand-ins -2, -3, ... in restore
 * order, which can never equal an inbound seq and survive every later round trip unchanged.
 */
class SnapshotPublicRefTest {

    private static final long PX = 1_500_000L;

    private static Order order(long id, Side side, long price, int qty, int peak, OrdType type, long ref) {
        Order o = new Order(id, id, side, qty, price, 1L, TimeInForce.GTC, peak, type);
        o.assignPublicRef(ref);
        return o;
    }

    /** Two levels a side, an iceberg mid-slice, a peg; references are the NEW's seq, unrelated to the ids. */
    private static MatchingEngine book() {
        MatchingEngine e = new MatchingEngine();
        e.addOrder(order(11, Side.BUY, PX, 10, 0, OrdType.LIMIT, 501));
        e.addOrder(order(12, Side.BUY, PX, 20, 0, OrdType.LIMIT, 502));
        e.addOrder(order(13, Side.BUY, PX - Prices.TICK, 30, 0, OrdType.LIMIT, 503));
        e.addOrder(order(14, Side.SELL, PX + Prices.TICK, 300, 100, OrdType.LIMIT, 504));
        e.addOrder(order(15, Side.SELL, PX + 2 * Prices.TICK, 40, 0, OrdType.LIMIT, 505));
        e.addOrder(order(16, Side.BUY, -1, 5, 0, OrdType.PEG_MID, 506));
        e.addOrder(order(17, Side.BUY, PX + Prices.TICK, 30, 0, OrdType.LIMIT, 507));   // 14's tip left at 70
        return e;
    }

    private static byte[] encode(MatchingEngine engine) {
        ExpandableDirectByteBuffer buffer = new ExpandableDirectByteBuffer(64);
        int length = new SnapshotCodec().encode(buffer, engine, 42L, 4_096L, 7L, 99L, 123L);
        byte[] body = new byte[length];
        buffer.getBytes(0, body);
        return body;
    }

    private static RestoredSnapshot decode(byte[] body) throws InvalidSnapshotException {
        return SnapshotCodec.decode(new UnsafeBuffer(body), body.length);
    }

    private static List<Long> refs(RestoredSnapshot snapshot) {
        return snapshot.orders().stream().map(o -> o.order().getPublicRef()).toList();
    }

    private static MatchingEngine restore(RestoredSnapshot snapshot) {
        MatchingEngine engine = new MatchingEngine();
        snapshot.applyTo(engine, new MatchingEngineHandler(engine, new OutboundPipeline().getRingBuffer()));
        return engine;
    }

    @Test
    void version3RoundTripsEveryReferenceInRestoreOrder() throws Exception {
        MatchingEngine original = book();

        RestoredSnapshot snapshot = decode(encode(original));

        assertEquals(3, snapshot.schemaVersion());
        assertEquals(List.of(501L, 502L, 503L, 504L, 505L, 506L), refs(snapshot), "bids, asks, then the peg pool");
        assertEquals(EngineStates.describe(original), EngineStates.describe(restore(snapshot)));
    }

    @Test
    void aVersion2SnapshotDecodesWithStandInsInRestoreOrder() throws Exception {
        MatchingEngine original = book();

        RestoredSnapshot snapshot = decode(SnapshotFiles.asVersion2Body(encode(original)));

        assertEquals(2, snapshot.schemaVersion());
        assertEquals(List.of(-2L, -3L, -4L, -5L, -6L, -7L), refs(snapshot));
        // Every other field is the same as the version 3 decode.
        List<String> withoutRefs = new ArrayList<>();
        for (String s : EngineStates.describe(original)) withoutRefs.add(s.replaceAll(" ref=-?\\d+", ""));
        List<String> restored = new ArrayList<>();
        for (String s : EngineStates.describe(restore(snapshot))) restored.add(s.replaceAll(" ref=-?\\d+", ""));
        assertEquals(withoutRefs, restored);
    }

    @Test
    void aStandInCanNeverEqualARealSeq() throws Exception {
        // Real references are inbound seqs: the sequencer numbers from 1 and the orders table requires > 0.
        for (long index = 0; index < 1_000_000; index++) {
            long ref = SnapshotCodec.standInRef(index);
            assertTrue(ref <= -2, "stand-in " + ref + " at " + index);
        }
        assertTrue(SnapshotCodec.standInRef(Integer.MAX_VALUE) < 0, "no overflow at any order count a body can hold");

        // A restored v2 book that then takes live orders: stand-ins and seqs never collide.
        MatchingEngine engine = restore(decode(SnapshotFiles.asVersion2Body(encode(book()))));
        engine.addOrder(order(21, Side.BUY, PX - 2 * Prices.TICK, 10, 0, OrdType.LIMIT, 1));
        engine.addOrder(order(22, Side.SELL, PX + 3 * Prices.TICK, 10, 0, OrdType.LIMIT, 2));
        Set<Long> seen = new HashSet<>();
        engine.visitResting((o, pegged) -> {
            assertTrue(o.getPublicRef() >= 1 || o.getPublicRef() <= -2, "ref " + o.getPublicRef());
            assertTrue(seen.add(o.getPublicRef()), "duplicate ref " + o.getPublicRef());
        });
        assertEquals(8, seen.size());
    }

    @Test
    void standInsSurviveAVersion3RoundTripUnchanged() throws Exception {
        RestoredSnapshot fromV2 = decode(SnapshotFiles.asVersion2Body(encode(book())));
        MatchingEngine restored = restore(fromV2);

        RestoredSnapshot again = decode(encode(restored));
        RestoredSnapshot thirdTime = decode(encode(restore(again)));

        assertEquals(3, again.schemaVersion());
        assertEquals(refs(fromV2), refs(again));
        assertEquals(refs(fromV2), refs(thirdTime));
        assertEquals(refs(fromV2), refs(decode(SnapshotFiles.asVersion2Body(encode(book())))),
                "the same v2 file always gives the same stand-ins");
    }

    @Test
    void aDuplicateReferenceIsRejected() {
        byte[] body = encode(book());
        orderAt(body, 1).publicRef(501L);   // the second bid now repeats the first's reference

        InvalidSnapshotException e = assertThrows(InvalidSnapshotException.class, () -> decode(body));
        assertTrue(e.getMessage().contains("duplicate public reference"), e.getMessage());
    }

    @Test
    void aZeroReferenceIsRejected() {
        byte[] body = encode(book());
        orderAt(body, 0).publicRef(0L);

        InvalidSnapshotException e = assertThrows(InvalidSnapshotException.class, () -> decode(body));
        assertTrue(e.getMessage().contains("never 0"), e.getMessage());
    }

    @Test
    void anOrderWithNoReferenceRoundTripsAsNoRef() throws Exception {
        MatchingEngine e = new MatchingEngine();
        e.addOrder(new Order(1, 1, Side.BUY, 10, PX, 1L, TimeInForce.GTC, 0, OrdType.LIMIT));   // never assigned
        e.addOrder(new Order(2, 2, Side.BUY, 10, PX, 1L, TimeInForce.GTC, 0, OrdType.LIMIT));

        assertEquals(List.of(Order.NO_REF, Order.NO_REF), refs(decode(encode(e))), "-1 is not a duplicate");
    }

    @Test
    void theOrderBlockGrewByTheReferenceOnly() {
        assertEquals(SnapshotCodec.V2_ORDER_BLOCK_LENGTH + Long.BYTES, RestingOrderEncoder.BLOCK_LENGTH);
        assertEquals(3, MessageHeaderEncoder.SCHEMA_VERSION);
    }

    private static RestingOrderEncoder orderAt(byte[] body, int i) {
        UnsafeBuffer buffer = new UnsafeBuffer(body);
        return new RestingOrderEncoder().wrap(buffer,
                SnapshotCodec.HEADER_LENGTH + i * SnapshotCodec.ORDER_LENGTH + MessageHeaderEncoder.ENCODED_LENGTH);
    }
}
