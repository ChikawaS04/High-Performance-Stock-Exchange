package net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import event.BookSnapshotEvent;
import event.ExecutionEvent;
import event.ExecutionEventType;
import http.UpgradeHandler.Identity;
import io.netty.channel.Channel;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.concurrent.GlobalEventExecutor;
import journal.OutboundRecordings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import publisher.ExecutionFrames;
import publisher.PreRoutingFrames;
import publisher.WebSocketPublisher;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Which channel gets which frame (P24-4, D9): two firms of two traders each, a viewer, and a signed-out visitor, on
 * the production publisher with the production channel identities.
 */
class OwnerRoutingTest {

    private static final long A = 5_001L;
    private static final long B = 5_002L;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ChannelGroup group = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final Map<String, EmbeddedChannel> channels = new LinkedHashMap<>();
    private final WebSocketPublisher publisher =
            new WebSocketPublisher(group, null, ChannelRegistry::participantOf);

    @BeforeEach
    void connect() {
        add("a1", new Identity(A, 11, true, null, Long.MAX_VALUE));
        add("a2", new Identity(A, 12, true, null, Long.MAX_VALUE));
        add("aViewer", new Identity(A, 13, false, null, Long.MAX_VALUE));
        add("b1", new Identity(B, 21, true, null, Long.MAX_VALUE));
        add("b2", new Identity(B, 22, true, null, Long.MAX_VALUE));
        add("visitor", Identity.PUBLIC);
        assertEquals(6, group.size(), "every channel is in the group");
    }

    @AfterEach
    void close() {
        channels.values().forEach(EmbeddedChannel::finishAndReleaseAll);
    }

    private EmbeddedChannel add(String name, Identity identity) {
        EmbeddedChannel ch = new EmbeddedChannel(DefaultChannelId.newInstance());
        if (identity != null) ch.attr(ChannelRegistry.IDENTITY).set(identity);
        channels.put(name, ch);
        group.add(ch);
        return ch;
    }

    private void publish(ExecutionEvent e) {
        try {
            publisher.executionHandler().onEvent(e, e.seq, true);
        } catch (Exception x) {
            throw new AssertionError(x);
        }
    }

    private static List<String> drain(Channel channel) {
        EmbeddedChannel ch = (EmbeddedChannel) channel;
        ch.runPendingTasks();
        List<String> out = new ArrayList<>();
        for (Object o; (o = ch.readOutbound()) != null; ) {
            TextWebSocketFrame f = (TextWebSocketFrame) o;
            out.add(f.text());
            f.release();
        }
        return out;
    }

    private List<JsonNode> frames(String name) {
        return drain(channels.get(name)).stream().map(this::parse).toList();
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new AssertionError(json, e);
        }
    }

    private List<String> types(String name) {
        return frames(name).stream().map(f -> f.path("type").asText()).toList();
    }

    private static ExecutionEvent fill(long seq, long aggressor, long passive, long remaining) {
        ExecutionEvent e = OutboundRecordings.fill(seq);
        e.aggressorParticipantId = aggressor;
        e.passiveParticipantId = passive;
        e.ownerParticipantId = aggressor;
        e.remainingQuantity = remaining;
        if (remaining == 0) e.eventType = ExecutionEventType.ORDER_FILLED;
        return e;
    }

    private static ExecutionEvent report(long seq, ExecutionEventType type, long orderId, long owner) {
        ExecutionEvent e = OutboundRecordings.report(seq, type, orderId);
        e.ownerParticipantId = owner;
        return e;
    }

    @Test
    void anOrderEventReachesItsOwnersChannelsOnly() {
        ExecutionFrames frames = new ExecutionFrames();
        long seq = 0;
        for (ExecutionEventType type : List.of(ExecutionEventType.ORDER_ACCEPTED, ExecutionEventType.ORDER_REJECTED,
                ExecutionEventType.ORDER_CANCELLED, ExecutionEventType.ORDER_EXPIRED)) {
            ExecutionEvent e = report(++seq, type, 7, A);
            publish(e);
            for (String name : List.of("a1", "a2", "aViewer")) {
                assertEquals(List.of(frames.toJson(e)), drain(channels.get(name)), name + " " + type);
            }
            for (String name : List.of("b1", "b2", "visitor")) {
                assertTrue(drain(channels.get(name)).isEmpty(), name + " " + type);
            }
        }
        publish(report(++seq, ExecutionEventType.ORDER_REJECTED, 7, -1L));   // names nobody: for nobody
        for (EmbeddedChannel ch : channels.values()) assertTrue(drain(ch).isEmpty());
    }

    @Test
    void eachSideOfAFillGetsOneExecWithNothingOfTheOther() {
        publish(fill(1, A, B, 0));
        JsonNode trade = null;
        for (String name : channels.keySet()) {
            List<JsonNode> seen = frames(name);
            assertEquals(name.equals("visitor") ? 1 : 2, seen.size(), name);
            assertEquals("TRADE", seen.get(0).path("type").asText(), "the print first");
            if (trade == null) trade = seen.get(0);
            assertEquals(trade, seen.get(0));
            if (name.equals("visitor")) continue;
            JsonNode exec = seen.get(1);
            assertEquals("EXEC", exec.path("type").asText());
            assertEquals(trade.path("seq"), exec.path("seq"));
            boolean a = name.startsWith("a");
            assertEquals(a ? "ORDER_FILLED" : "ORDER_PARTIALLY_FILLED", exec.path("execType").asText());
            assertEquals(a ? 1_001 : -1, exec.path("orderId").asLong());
            assertEquals(a ? 0 : -1, exec.path("remainingQuantity").asLong());
            assertEquals(a ? A : -1, exec.path("aggressorParticipantId").asLong());
            assertEquals(a ? -1 : B, exec.path("passiveParticipantId").asLong());
            assertEquals(a ? -1 : 5_001, exec.path("passiveOrderId").asLong());
            assertEquals(4, exec.path("filledQuantity").asLong());
        }
    }

    @Test
    void aFirmTradingWithItselfGetsOneExecWithBothSides() {
        ExecutionEvent e = fill(1, B, B, 3);
        publish(e);
        for (String name : List.of("b1", "b2")) {
            List<String> seen = drain(channels.get(name));
            assertEquals(2, seen.size(), name);
            assertEquals(new ExecutionFrames().toJson(e), seen.get(1), name);
        }
        assertEquals(List.of("TRADE"), types("a1"));
        assertEquals(List.of("TRADE"), types("visitor"));
    }

    @Test
    void sessionsAndBooksReachEveryone() throws Exception {
        publish(report(1, ExecutionEventType.SESSION_OPENED, -1, -1L));
        BookSnapshotEvent book = new BookSnapshotEvent();
        book.bestBid = -1;
        book.bestAsk = -1;
        publisher.snapshotHandler().onEvent(book, 0, true);
        for (String name : channels.keySet()) assertEquals(List.of("SESSION", "BOOK"), types(name), name);
    }

    /** From the moment its credential ends a channel is nobody's, before it has closed; one not yet bound, too. */
    @Test
    void aRevokedChannelAndOneWithoutAnIdentityGetPublicFramesOnly() {
        channels.get("a1").attr(ChannelRegistry.IDENTITY).set(Identity.PUBLIC);
        add("unbound", null);
        publish(report(1, ExecutionEventType.ORDER_ACCEPTED, 7, A));
        publish(fill(2, A, B, 1));
        assertEquals(List.of("TRADE"), types("a1"));
        assertEquals(List.of("TRADE"), types("unbound"));
        assertEquals(List.of("EXEC", "TRADE", "EXEC"), types("a2"));
    }

    /**
     * With sign-in off every channel is the house: over a long random session its EXEC and SESSION frames are, byte
     * for byte and in order, what the serializer from before P24-4 made of the same events. TRADE is the only addition.
     */
    @Test
    void asTheHouseOnlyTradeIsNew() {
        EmbeddedChannel house = add("house", Identity.HOUSE);
        PreRoutingFrames before = new PreRoutingFrames();
        Random random = new Random(24);
        ExecutionEventType[] types = ExecutionEventType.values();
        int fills = 0;
        for (long seq = 1; seq <= 5_000; seq++) {
            ExecutionEventType type = types[random.nextInt(types.length)];
            boolean fill = type == ExecutionEventType.ORDER_FILLED || type == ExecutionEventType.ORDER_PARTIALLY_FILLED;
            boolean session = type == ExecutionEventType.SESSION_OPENED || type == ExecutionEventType.SESSION_CLOSED;
            ExecutionEvent e = fill ? fill(seq, 1, 1, type == ExecutionEventType.ORDER_FILLED ? 0 : 1 + random.nextInt(90))
                    : report(seq, type, random.nextInt(1_000), session ? -1 : 1);
            e.commandSeq = random.nextInt(5_000);
            publish(e);
            List<String> seen = drain(house);
            if (fill) {
                fills++;
                JsonNode trade = parse(seen.remove(0));
                assertEquals("TRADE", trade.path("type").asText());
                assertEquals(e.tradeId, trade.path("tradeId").asLong());
                assertEquals(e.filledQuantity, trade.path("quantity").asLong());
            }
            assertEquals(List.of(before.toJson(e)), seen);
        }
        assertTrue(fills > 500);
    }

    /** Amendment c: a resting order's owner is told only what traded, and still knows when its order is done. */
    @Test
    void aRestingOrderFilledInOneTradeOrTwoEndsFilledFromItsOwnLeaves() {
        ReferenceClient client = new ReferenceClient();
        ExecutionEvent one = report(1, ExecutionEventType.ORDER_ACCEPTED, 5_003, B);
        one.remainingQuantity = 6;
        ExecutionEvent two = report(2, ExecutionEventType.ORDER_ACCEPTED, 5_004, B);
        two.remainingQuantity = 9;
        publish(one);
        publish(two);
        publish(fill(3, A, B, 50));            // 6 of order 5003, and the aggressor goes on
        publish(fill(4, A, B, 0));             // 7 of order 5004, and the aggressor is done
        ExecutionEvent last = fill(5, A, B, 7);
        last.passiveOrderId = 5_004;
        last.filledQuantity = 2;
        publish(last);
        drain(channels.get("b1")).forEach(client::onFrame);
        assertEquals(List.of("5003 ACCEPTED 6", "5004 ACCEPTED 9", "5003 FILLED", "5004 LEAVES 2", "5004 FILLED"),
                client.history());
        assertTrue(client.open().isEmpty());
        assertEquals(List.of(2_003L, 2_004L, 2_005L), client.trades());
    }

    /** Amendment b: TRADE and EXEC of a fill share a seq; each is applied once, live, resent or both. */
    @Test
    void aTradeAndItsExecAreEachAppliedOnceAcrossAReconnect() {
        ExecutionFrames frames = new ExecutionFrames();
        ReferenceClient client = new ReferenceClient();
        ExecutionEvent accepted = report(1, ExecutionEventType.ORDER_ACCEPTED, 5_002, B);
        accepted.remainingQuantity = 21;
        ExecutionEvent split = fill(2, A, B, 1);                                       // 5 of 5002
        ExecutionEvent missed = fill(4, A, B, 1);
        missed.passiveOrderId = 5_002;                                                 // 7 more
        ExecutionEvent live = fill(6, A, B, 1);
        live.passiveOrderId = 5_002;                                                   // 9: done
        client.onFrame(frames.execJson(accepted, B));
        client.onFrame(frames.publicJson(split));                                      // and the connection drops
        assertEquals("{\"type\":\"RESEND\",\"fromSeq\":2}", client.reconnected(), "the seq it has half of, again");
        client.onFrame(frames.publicJson(live));                                       // live, ahead of the resend
        for (ExecutionEvent e : List.of(split, missed, live)) {
            client.onFrame(frames.publicJson(e));
            client.onFrame(frames.execJson(e, B));
        }
        client.onFrame("{\"type\":\"RESEND_COMPLETE\",\"fromSeq\":2,\"toSeq\":6,\"count\":3}");
        client.onFrame(frames.execJson(live, B));                                      // live, behind the resend
        assertEquals(List.of("5002 ACCEPTED 21", "5002 LEAVES 16", "5002 LEAVES 9", "5002 FILLED"), client.history());
        assertEquals(List.of(2_002L, 2_004L, 2_006L), client.trades());
        assertEquals(6, client.lastSeq());
    }
}
