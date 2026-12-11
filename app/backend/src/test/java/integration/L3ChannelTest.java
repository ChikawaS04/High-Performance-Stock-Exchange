package integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import market.MarketDataService;
import net.WebSocketServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import publisher.L3Client;
import publisher.TradeLogger;
import publisher.WebSocketPublisher;
import session.VenueStartup;
import util.EpochNanoClock;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The L3 channel end to end (P23-2): the production {@link journal.JournaledPipeline} with its L3 builder,
 * a real {@link WebSocketServer} on an ephemeral port, and {@link java.net.http.WebSocket} clients. The
 * image is consumed before the port binds, a subscriber gets the snapshot then every event with no gap,
 * its book matches BOOK, ACCEPTED's ref names its L3 order, BOOK frames are identical with and without
 * L3, and a restart starts at L3 seq 1 with the same references.
 */
class L3ChannelTest {

    private static final long TIMEOUT_MS = 5_000;
    private static final long PX = 1_500_000L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path root;

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private JournaledVenue venue;
    private WebSocketServer server;
    private final List<WebSocket> sockets = new ArrayList<>();

    private void startVenue() throws Exception {
        venue = JournaledVenue.create(root);
        gateway.OrderGateway gateway = venue.gateway();
        server = new WebSocketServer(0, gateway, new EpochNanoClock(), null, venue.pipeline(), null, null, null,
                venue.pipeline().l3Publisher());
        WebSocketPublisher publisher = new WebSocketPublisher(server.getChannelGroup(), server.getBookFrameCache());
        venue.outbound().handleEventsWith(publisher.executionHandler(), new TradeLogger());
        venue.snapshots().handleEventsWith(publisher.snapshotHandler(), new MarketDataService());
        VenueStartup.start(venue.config(), venue.pipeline(), server, gateway, JournaledVenue.CLOCK);
    }

    private void stopVenue() throws Exception {
        for (WebSocket ws : sockets) ws.abort();
        sockets.clear();
        if (server != null) server.stop();
        server = null;
        if (venue != null) venue.close();
        venue = null;
    }

    @AfterEach
    void tearDown() throws Exception {
        stopVenue();
    }

    /** Every text frame a client received, in order. */
    private static final class Frames implements WebSocket.Listener {
        private final List<String> frames = new ArrayList<>();
        private final StringBuilder partial = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                synchronized (frames) {
                    frames.add(partial.toString());
                }
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        List<String> all() {
            synchronized (frames) {
                return new ArrayList<>(frames);
            }
        }

        List<String> ofType(String type) {
            List<String> out = new ArrayList<>();
            for (String f : all()) if (f.contains("\"type\":\"" + type + "\"")) out.add(f);
            return out;
        }
    }

    private record Conn(WebSocket ws, Frames frames) {
        void send(String json) throws Exception {
            ws.sendText(json, true).get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
    }

    private Conn connect() throws Exception {
        Frames frames = new Frames();
        WebSocket ws = http.newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:" + server.boundPort() + "/ws"), frames)
                .get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        sockets.add(ws);
        return new Conn(ws, frames);
    }

    private JsonNode health() {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                            URI.create("http://localhost:" + server.boundPort() + "/health")).GET()
                    .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
            return MAPPER.readTree(r.body());
        } catch (Exception e) {
            throw new AssertionError("GET /health failed", e);
        }
    }

    private static boolean await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }
        return condition.getAsBoolean();
    }

    private static String order(long id, String side, long price, long qty) {
        return "{\"type\":\"NEW\",\"clOrdId\":" + id + ",\"side\":\"" + side + "\",\"price\":" + price
                + ",\"qty\":" + qty + ",\"symbol\":\"ASML\"}";
    }

    private static L3Client replay(List<String> frames) {
        L3Client c = new L3Client();
        for (String f : frames) c.onFrame(f);
        return c;
    }

    private static List<long[]> bookSide(JsonNode book, String side) {
        List<long[]> out = new ArrayList<>();
        for (JsonNode level : book.get(side)) out.add(new long[] {level.get(0).asLong(), level.get(1).asLong()});
        return out;
    }

    private static void assertSameLevels(List<long[]> expected, List<long[]> actual, String what) {
        assertEquals(expected.size(), actual.size(), what + " level count");
        for (int i = 0; i < expected.size(); i++) assertArrayEquals(expected.get(i), actual.get(i), what + " level " + i);
    }

    @Test
    void theImageIsConsumedBeforeThePortBindsAndHealthShowsTheBuilder() throws Exception {
        startVenue();
        JsonNode l3 = health().path("l3");
        assertEquals("UP", l3.path("state").asText());
        assertEquals(1, l3.path("seq").asLong(), "RESET only: a fresh venue has an empty image");
        assertEquals(0, l3.path("subscribers").asInt());
    }

    @Test
    void aSubscriberGetsTheSnapshotThenEveryEventAndItsBookMatchesBook() throws Exception {
        startVenue();
        Conn trader = connect();
        trader.send(order(1, "BUY", PX, 100));
        trader.send(order(2, "BUY", PX, 50));
        assertTrue(await(() -> health().path("l3").path("seq").asLong() == 3));

        Conn watcher = connect();
        watcher.send("{\"type\":\"L3_SUBSCRIBE\"}");
        assertTrue(await(() -> watcher.frames().ofType("L3_SNAPSHOT").size() == 1), "snapshot");
        assertTrue(await(() -> health().path("l3").path("subscribers").asInt() == 1));
        JsonNode snap = MAPPER.readTree(watcher.frames().ofType("L3_SNAPSHOT").get(0));
        assertEquals(3, snap.get("seq").asLong());
        assertEquals(JournaledVenue.BUSINESS_DATE, snap.get("businessDate").asInt());

        trader.send(order(3, "SELL", PX + 100, 30));
        trader.send(order(4, "SELL", PX, 120));                 // fills both bids, rests 0
        trader.send("{\"type\":\"CANCEL\",\"clOrdId\":5,\"origClOrdId\":3}");
        trader.send(order(6, "BUY", PX - 100, 10));
        // ADD 3; EXECUTE 1 (100) and EXECUTE 2 (20); DELETE 3; ADD 6: L3 seq 4 to 8.
        assertTrue(await(() -> health().path("l3").path("seq").asLong() == 8), () -> health().toString());
        assertTrue(await(() -> replay(watcher.frames().all()).seq() == 8));

        L3Client client = replay(watcher.frames().all());
        assertEquals(0, client.gaps());
        assertEquals(5, client.applied());
        // The newest BOOK after everything settled is the same book.
        assertTrue(await(() -> !trader.frames().ofType("BOOK").isEmpty()));
        List<String> books = trader.frames().ofType("BOOK");
        JsonNode book = MAPPER.readTree(books.get(books.size() - 1));
        assertSameLevels(bookSide(book, "bids"), client.levels(true), "bids");
        assertSameLevels(bookSide(book, "asks"), client.levels(false), "asks");

        // ACCEPTED's ref names the order the L3 stream added.
        Set<Long> refs = new HashSet<>();
        for (String f : trader.frames().ofType("EXEC")) {
            JsonNode n = MAPPER.readTree(f);
            if ("ORDER_ACCEPTED".equals(n.get("execType").asText())) refs.add(n.get("ref").asLong());
        }
        Set<Long> added = new HashSet<>();
        for (String f : watcher.frames().ofType("L3")) {
            JsonNode n = MAPPER.readTree(f);
            if ("ADD".equals(n.get("event").asText())) added.add(n.get("ref").asLong());
        }
        for (JsonNode level : snap.get("bids")) for (JsonNode o : level.get(1)) added.add(o.get(0).asLong());
        assertEquals(refs, added);

        // The trader never subscribed: it got no L3 frame.
        assertTrue(trader.frames().ofType("L3").isEmpty());
        assertTrue(trader.frames().ofType("L3_SNAPSHOT").isEmpty());
    }

    @Test
    void bookFramesAreTheSameForAClientWithAndWithoutL3() throws Exception {
        startVenue();
        Conn plain = connect();
        Conn withL3 = connect();
        withL3.send("{\"type\":\"L3_SUBSCRIBE\"}");
        assertTrue(await(() -> withL3.frames().ofType("L3_SNAPSHOT").size() == 1));
        for (int i = 1; i <= 10; i++) {
            plain.send(order(i, i % 2 == 0 ? "BUY" : "SELL", PX + (i % 3) * 100L, 10L * i));
        }
        assertTrue(await(() -> health().path("appliedInboundSeq").asLong() == JournaledVenue.OPEN_SEQ + 10));
        // One BOOK on connect, then one per command.
        assertTrue(await(() -> plain.frames().ofType("BOOK").size() >= 11 && withL3.frames().ofType("BOOK").size() >= 11));
        List<String> a = plain.frames().ofType("BOOK");
        List<String> b = withL3.frames().ofType("BOOK");
        assertEquals(a.subList(a.size() - 10, a.size()), b.subList(b.size() - 10, b.size()));
    }

    @Test
    void unsubscribeAndCloseRemoveTheSubscriber() throws Exception {
        startVenue();
        Conn a = connect();
        Conn b = connect();
        a.send("{\"type\":\"L3_SUBSCRIBE\"}");
        b.send("{\"type\":\"L3_SUBSCRIBE\"}");
        assertTrue(await(() -> health().path("l3").path("subscribers").asInt() == 2));
        a.send("{\"type\":\"L3_UNSUBSCRIBE\"}");
        assertTrue(await(() -> health().path("l3").path("subscribers").asInt() == 1));
        b.ws().abort();
        assertTrue(await(() -> health().path("l3").path("subscribers").asInt() == 0), "closed while subscribed");
        int before = a.frames().ofType("L3").size();
        Conn trader = connect();
        trader.send(order(1, "BUY", PX, 1));
        assertTrue(await(() -> health().path("l3").path("seq").asLong() == 2));
        assertEquals(before, a.frames().ofType("L3").size(), "no events after unsubscribe");
    }

    @Test
    void aRestartStartsAtL3SeqOneWithTheSameReferences() throws Exception {
        startVenue();
        Conn trader = connect();
        trader.send(order(1, "BUY", PX, 100));
        trader.send(order(2, "SELL", PX + 100, 40));
        trader.send(order(3, "BUY", PX, 60));
        trader.send(order(4, "BUY", PX, 70));
        trader.send(order(5, "SELL", PX, 70));                 // fills order 1 by 70
        assertTrue(await(() -> health().path("l3").path("seq").asLong() == 6));
        Conn first = connect();
        first.send("{\"type\":\"L3_SUBSCRIBE\"}");
        assertTrue(await(() -> first.frames().ofType("L3_SNAPSHOT").size() == 1));
        JsonNode before = MAPPER.readTree(first.frames().ofType("L3_SNAPSHOT").get(0));
        stopVenue();

        startVenue();
        Conn second = connect();
        second.send("{\"type\":\"L3_SUBSCRIBE\"}");
        assertTrue(await(() -> second.frames().ofType("L3_SNAPSHOT").size() == 1));
        JsonNode after = MAPPER.readTree(second.frames().ofType("L3_SNAPSHOT").get(0));
        assertEquals(1 + 4, after.get("seq").asLong(), "RESET, then one ADD per resting order");
        assertEquals(before.get("bids").toString(), after.get("bids").toString());
        assertEquals(before.get("asks").toString(), after.get("asks").toString());
    }
}
