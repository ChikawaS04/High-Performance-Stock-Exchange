package publisher;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import event.L3Event;
import event.L3EventType;
import market.L3Book;
import model.Side;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The L3 wire frames (P23-2): shapes, fixed keys, signed references, and nothing that names an owner (D1). */
class L3FramesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> FORBIDDEN = Set.of("orderId", "clOrdId", "participant", "participantId",
            "aggressorParticipantId", "passiveParticipantId", "firm", "owner", "trader", "commandSeq");

    static L3Event event(L3EventType type, long ref, Side side, long price, long qty, long tradeId, long execSeq) {
        L3Event e = new L3Event();
        e.type = type;
        e.ref = ref;
        e.side = side;
        e.price = price;
        e.qty = qty;
        e.tradeId = tradeId;
        e.execSeq = execSeq;
        e.businessDate = 20261211;
        e.timestamp = 1_765_459_200_123_456_789L;
        e.commandSeq = 4242;
        return e;
    }

    private static JsonNode json(byte[] bytes) throws Exception {
        return MAPPER.readTree(new String(bytes, StandardCharsets.UTF_8));
    }

    private static Set<String> keys(JsonNode n) {
        Set<String> out = new TreeSet<>();
        for (Iterator<String> it = n.fieldNames(); it.hasNext(); ) out.add(it.next());
        return out;
    }

    @Test
    void anExecuteFrameCarriesEveryKeyAndItsTradeId() throws Exception {
        L3Frames frames = new L3Frames();
        JsonNode n = json(frames.event(event(L3EventType.EXECUTE, 16620001, Side.SELL, 2_301_600, 200, 694_301,
                16_620_412), 813));
        assertEquals(Set.of("type", "seq", "event", "ref", "side", "price", "qty", "tradeId", "execSeq", "timestamp"),
                keys(n));
        assertEquals("L3", n.get("type").asText());
        assertEquals(813, n.get("seq").asLong());
        assertEquals("EXECUTE", n.get("event").asText());
        assertEquals(16620001, n.get("ref").asLong());
        assertEquals("SELL", n.get("side").asText());
        assertEquals(2_301_600, n.get("price").asLong());
        assertEquals(200, n.get("qty").asLong());
        assertEquals(694_301, n.get("tradeId").asLong());
        assertEquals(16_620_412, n.get("execSeq").asLong());
        assertEquals(1_765_459_200_123_456_789L, n.get("timestamp").asLong());
    }

    @Test
    void addAndDeleteFramesCarryTradeIdMinusOne() throws Exception {
        L3Frames frames = new L3Frames();
        JsonNode add = json(frames.event(event(L3EventType.ADD, 5, Side.BUY, 2_301_500, 300, -1, 9), 2));
        JsonNode del = json(frames.event(event(L3EventType.DELETE, 5, Side.BUY, 2_301_500, 300, -1, 10), 3));
        assertEquals("ADD", add.get("event").asText());
        assertEquals("DELETE", del.get("event").asText());
        assertEquals(-1, add.get("tradeId").asLong());
        assertEquals(-1, del.get("tradeId").asLong());
        assertEquals(keys(add), keys(del));
    }

    @Test
    void referencesAreSigned() throws Exception {
        L3Frames frames = new L3Frames();
        JsonNode n = json(frames.event(event(L3EventType.ADD, -2, Side.BUY, 2_301_500, 100, -1, 9), 2));
        assertEquals(-2, n.get("ref").asLong());
        L3Book book = new L3Book();
        book.add(-3, Side.SELL, 2_301_600, 7);
        JsonNode s = json(frames.snapshot(book, 2, 9, 20261211, 1));
        assertEquals(-3, s.get("asks").get(0).get(1).get(0).get(0).asLong());
    }

    @Test
    void theSnapshotHasLevelsBestFirstAndOrdersInQueueOrder() throws Exception {
        L3Book book = new L3Book();
        book.add(16619877, Side.BUY, 2_301_500, 300);
        book.add(-2, Side.BUY, 2_301_500, 100);
        book.add(16619902, Side.BUY, 2_301_400, 200);
        book.add(16620001, Side.SELL, 2_301_600, 500);
        book.add(16620010, Side.SELL, 2_301_600, 400);
        book.add(16620044, Side.SELL, 2_301_600, 300);
        String text = new String(new L3Frames().snapshot(book, 812, 16_620_411, 20261211, 1_765_459_200_123_456_789L),
                StandardCharsets.UTF_8);
        assertEquals("{\"type\":\"L3_SNAPSHOT\",\"seq\":812,\"execSeq\":16620411,\"businessDate\":20261211,"
                + "\"timestamp\":1765459200123456789,"
                + "\"bids\":[[2301500,[[16619877,300],[-2,100]]],[2301400,[[16619902,200]]]],"
                + "\"asks\":[[2301600,[[16620001,500],[16620010,400],[16620044,300]]]]}", text);
    }

    @Test
    void anEmptyBookIsAnEmptySnapshot() throws Exception {
        JsonNode n = json(new L3Frames().snapshot(new L3Book(), 1, 0, -1, 0));
        assertEquals(0, n.get("bids").size());
        assertEquals(0, n.get("asks").size());
        assertEquals(1, n.get("seq").asLong());
        assertEquals(-1, n.get("businessDate").asInt());
    }

    @Test
    void theNoticesHaveTheirFixedShapes() throws Exception {
        L3Frames frames = new L3Frames();
        assertEquals("{\"type\":\"L3_DROPPED\",\"reason\":\"SLOW\",\"seq\":813}",
                new String(frames.dropped("SLOW", 813), StandardCharsets.UTF_8));
        assertEquals("{\"type\":\"L3_REJECTED\",\"reason\":\"INTERVAL\",\"retryAfterMs\":1400}",
                new String(frames.rejected("INTERVAL", 1400), StandardCharsets.UTF_8));
    }

    @Test
    void noFrameNamesAnOwner() throws Exception {
        L3Frames frames = new L3Frames();
        L3Book book = new L3Book();
        book.add(1, Side.BUY, 1_000_000, 1);
        List<JsonNode> all = new ArrayList<>();
        for (L3EventType t : List.of(L3EventType.ADD, L3EventType.EXECUTE, L3EventType.DELETE)) {
            all.add(json(frames.event(event(t, 1, Side.BUY, 1_000_000, 1, 5, 6), 2)));
        }
        all.add(json(frames.snapshot(book, 2, 6, 20261211, 1)));
        all.add(json(frames.dropped("SLOW", 2)));
        all.add(json(frames.rejected("INTERVAL", 2)));
        for (JsonNode n : all) {
            for (String k : keys(n)) assertFalse(FORBIDDEN.contains(k), k + " in " + n);
        }
    }

    @Test
    void oneInstanceReusesItsBufferWithoutMixingFrames() throws Exception {
        L3Frames frames = new L3Frames();
        byte[] a = frames.event(event(L3EventType.ADD, 1, Side.BUY, 1_000_000, 1, -1, 1), 2);
        byte[] b = frames.dropped("SLOW", 2);
        byte[] c = frames.event(event(L3EventType.ADD, 1, Side.BUY, 1_000_000, 1, -1, 1), 2);
        assertTrue(a != c, "a new array per frame");
        assertEquals(new String(a, StandardCharsets.UTF_8), new String(c, StandardCharsets.UTF_8));
        assertEquals("L3_DROPPED", json(b).get("type").asText());
    }
}
