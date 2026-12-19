package integration;

import auth.AuthCounters;
import auth.AuthLimiter;
import auth.AuthService;
import auth.AuthSettings;
import auth.PasswordHasher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.Database;
import db.RequiresTestDatabase;
import db.TestDatabase;
import gateway.OrderGateway;
import http.ApiService;
import http.AuthRoutes;
import net.ReferenceClient;
import net.ResendService;
import net.WebSocketServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import publisher.ExecutionFrames;
import publisher.WebSocketPublisher;
import reporter.Reporter;
import session.VenueStartup;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static integration.ReporterHarness.await;
import static integration.ReporterHarness.awaitCheckpoint;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Ownership through the whole venue with sign-in enforced (P24-4): sockets, engine, journal, RESEND, Reporter and
 * {@code /api}, for two firms of two traders each, a viewer and a signed-out visitor. And {@code /api} with sign-in
 * off, as live.
 */
@RequiresTestDatabase
class OwnershipVenueTest {

    private static final long AWAIT_MS = 15_000L;
    private static final String ORIGIN = "http://localhost:5173";
    private static final String PASSWORD = "trader password long";
    private static final long A = 5_001L;
    private static final long B = 5_002L;
    private static final long PX = 1_500_000L;

    @TempDir
    Path root;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final List<Client> clients = new ArrayList<>();
    private final AtomicInteger authConnections = new AtomicInteger();
    private volatile long now = 1_797_483_600L * 1_000_000_000L;

    private JournaledVenue venue;
    private WebSocketServer server;
    private AuthService service;
    private Reporter reporter;

    private long a1;
    private long a2;
    private long aViewer;
    private long b1;
    private long b2;

    @BeforeEach
    void participants() {
        TestDatabase.cleanAndMigrate();
        for (long firm : new long[]{A, B}) {
            TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                            + " status, created_ts) VALUES (" + firm + ", 'Firm " + firm + "', 'EXTERNAL', 'FIRM', 'MEMBER',"
                            + " 'ACTIVE', 1)", "INSERT INTO account (participant_id) VALUES (" + firm + ")");
        }
        a1 = trader(A, "a1@a.test", "TRADER");
        a2 = trader(A, "a2@a.test", "TRADER");
        aViewer = trader(A, "v@a.test", "VIEWER");
        b1 = trader(B, "b1@b.test", "TRADER");
        b2 = trader(B, "b2@b.test", "TRADER");
    }

    private static long trader(long firm, String email, String role) {
        TestDatabase.execute("INSERT INTO trader (participant_id, email, display_name, role, status, created_ts) VALUES ("
                + firm + ", '" + email + "', '" + email + "', '" + role + "', 'ACTIVE', 1)");
        return Long.parseLong(TestDatabase.queryOne("SELECT max(trader_id) FROM trader"));
    }

    @AfterEach
    void stop() throws Exception {
        for (Client c : clients) c.ws.abort();
        if (reporter != null) reporter.stop();
        if (server != null) server.stop();
        if (venue != null) venue.close();
    }

    private void start(boolean enforced) throws Exception {
        start(enforced, TestDatabase.database()::connect);
    }

    private void start(boolean enforced, ApiService.ConnectionSource authDatabase) throws Exception {
        AuthSettings d = AuthSettings.defaults();
        AuthSettings settings = new AuthSettings(enforced, d.allowedOrigins(), d.sessionIdleNanos(), d.sessionMaxNanos(),
                d.adminIdleNanos(), d.adminMaxNanos(), d.demoIdleNanos(), d.demoMaxNanos(), d.demoPerHour(),
                d.setupLinkTtlNanos(), d.loginPerMinute(), d.loginBurst(), d.emailPerMinute(), d.emailBurst(),
                d.publicPerSecond(), d.publicBurst(), d.lockoutFailures(), d.lockoutNanos());
        service = new AuthService(settings, new PasswordHasher(64, 1, 1), () -> now, new AuthCounters(enforced));
        AuthRoutes routes = new AuthRoutes(service, new AuthLimiter(settings), () -> {
            authConnections.incrementAndGet();
            return authDatabase.connect();
        });
        venue = JournaledVenue.create(root);
        OrderGateway gateway = venue.gateway();
        server = new WebSocketServer(0, gateway, () -> now, new ResendService(venue.pipeline().outboundHistory(),
                new ExecutionFrames()), venue.pipeline(), new ApiService(TestDatabase.database()::connect), null, null,
                null, routes);
        WebSocketPublisher publisher = new WebSocketPublisher(server.getChannelGroup(), server.getBookFrameCache(),
                server.participants());
        venue.outbound().handleEventsWith(publisher.executionHandler());
        venue.snapshots().handleEventsWith(publisher.snapshotHandler());
        VenueStartup.start(venue.config(), venue.pipeline(), server, gateway, JournaledVenue.CLOCK);
    }

    private void report() {
        reporter = ReporterHarness.reporter(venue);
        reporter.start();
    }

    // ------------------------------------------------------------------ credentials and clients

    private interface SqlCall<T> {
        T run(Connection c) throws SQLException;
    }

    private static <T> T db(SqlCall<T> call) {
        try (Connection c = TestDatabase.database().connect()) {
            return call.run(c);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private String key(long firm, long traderId, boolean trade, boolean read) {
        return "Bearer " + db(c -> service.issueApiKey(c, firm, traderId, "test", trade, read, 0L, "test")).key();
    }

    private String cookie(long traderId, String email) {
        AuthService.IssuedLink link = db(c -> service.issueSetupLink(c, traderId, 0L, "RESET", 0L, traderId, "test"));
        db(c -> service.setup(c, link.token(), PASSWORD));
        return "__Host-credo_session=" + db(c -> service.login(c, email, PASSWORD, null, "test")).token();
    }

    /** Everything a channel was sent, in order, also given to a {@link ReferenceClient}. */
    private final class Client implements WebSocket.Listener {
        final List<JsonNode> seen = new CopyOnWriteArrayList<>();
        final ReferenceClient view;
        final StringBuilder part = new StringBuilder();
        WebSocket ws;

        Client(ReferenceClient view) {
            this.view = view;
        }

        @Override
        public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                String text = part.toString();
                part.setLength(0);
                synchronized (view) {
                    view.onFrame(text);
                }
                try {
                    seen.add(mapper.readTree(text));
                } catch (Exception e) {
                    throw new AssertionError(text, e);
                }
            }
            w.request(1);
            return null;
        }

        void send(String json) throws Exception {
            ws.sendText(json, true).get(AWAIT_MS, TimeUnit.MILLISECONDS);
        }

        void limit(long id, String side, long price, long qty) throws Exception {
            send("{\"type\":\"NEW\",\"clOrdId\":" + id + ",\"side\":\"" + side + "\",\"price\":" + price + ",\"qty\":" + qty
                    + ",\"symbol\":\"ASML\"}");
        }

        void cancel(long id, long original) throws Exception {
            send("{\"type\":\"CANCEL\",\"clOrdId\":" + id + ",\"origClOrdId\":" + original + "}");
        }

        List<JsonNode> frames(String type) {
            return seen.stream().filter(f -> f.path("type").asText().equals(type)).toList();
        }

        /** {@code seq:execType:orderId/passiveOrderId}, one per EXEC. */
        List<String> execs() {
            return frames("EXEC").stream().map(f -> f.path("seq").asLong() + ":" + f.path("execType").asText() + ":"
                    + f.path("orderId").asLong() + "/" + f.path("passiveOrderId").asLong()).toList();
        }

        Map<Long, Long> open() {
            synchronized (view) {
                return view.open();
            }
        }

        List<Long> trades() {
            synchronized (view) {
                return view.trades();
            }
        }
    }

    private Client connect(String authorization) throws Exception {
        return connect(authorization, new ReferenceClient());
    }

    private Client connect(String authorization, ReferenceClient view) throws Exception {
        Client c = new Client(view);
        WebSocket.Builder b = http.newWebSocketBuilder();
        if (authorization != null) b.header("Authorization", authorization);
        c.ws = b.buildAsync(URI.create("ws://127.0.0.1:" + server.boundPort() + "/ws"), c)
                .get(AWAIT_MS, TimeUnit.MILLISECONDS);
        clients.add(c);
        return c;
    }

    private long published() {
        return venue.pipeline().outboundHistory().publishedSeq();
    }

    private void awaitPublished(long outboundSeq) {
        await("outbound seq " + outboundSeq, () -> published() >= outboundSeq);
    }

    private HttpResponse<String> get(String path, String... headers) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.boundPort() + path));
            if (headers.length > 0) b.headers(headers);
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private JsonNode json(HttpResponse<String> r) {
        assertEquals(200, r.statusCode(), r.body());
        try {
            return mapper.readTree(r.body());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    // ------------------------------------------------------------------ the stream

    @Test
    void eachFirmSeesItsOwnOrdersAndEveryoneTheTape() throws Exception {
        start(true);
        Client ca1 = connect(key(A, a1, true, true));
        Client ca2 = connect(key(A, a2, true, true));
        Client view = connect(key(A, aViewer, false, true));
        Client cb1 = connect(key(B, b1, true, true));
        Client cb2 = connect(key(B, b2, true, true));
        Client visitor = connect(null);
        await("six channels", () -> server.getChannelGroup().size() == 6);

        ca1.limit(7, "SELL", PX, 10);                      // seq 2
        awaitPublished(2);
        cb1.limit(7, "BUY", PX, 4);                        // seq 3: firm B's own 7 takes 4
        awaitPublished(3);
        cb2.cancel(8, 7);                                  // seq 4: B's 7 is done, A's is not B's to cancel
        awaitPublished(4);
        ca2.limit(7, "SELL", PX + 100, 1);                 // seq 5: the firm's id, whichever trader used it
        awaitPublished(5);
        cb2.limit(9, "BUY", PX, 6);                        // seq 6: the rest of it
        awaitPublished(6);
        ca2.limit(10, "BUY", PX - 100, 3);                 // seq 7
        awaitPublished(7);
        ca1.cancel(11, 10);                                // seq 8: another trader of the same firm may
        awaitPublished(8);

        List<String> firmA = List.of("2:ORDER_ACCEPTED:7/-1", "3:ORDER_PARTIALLY_FILLED:-1/7", "5:ORDER_REJECTED:7/-1",
                "6:ORDER_PARTIALLY_FILLED:-1/7", "7:ORDER_ACCEPTED:10/-1", "8:ORDER_CANCELLED:10/-1");
        List<String> firmB = List.of("3:ORDER_FILLED:7/-1", "4:ORDER_REJECTED:7/-1", "6:ORDER_FILLED:9/-1");
        for (Client c : List.of(ca1, ca2, view)) {
            await("firm A's events", () -> c.execs().size() >= firmA.size());
            assertEquals(firmA, c.execs());
            assertTrue(c.open().isEmpty(), "two trades of 4 and 6 filled its 10");
            assertTrue(c.view.history().contains("7 FILLED"));
        }
        for (Client c : List.of(cb1, cb2)) {
            await("firm B's events", () -> c.execs().size() >= firmB.size());
            assertEquals(firmB, c.execs());
        }
        for (Client c : clients) {
            await("both trades", () -> c.frames("TRADE").size() == 2);
            assertEquals(ca1.frames("TRADE"), c.frames("TRADE"));
            String other = List.of(ca1, ca2, view).contains(c) ? "5002" : "5001";
            for (JsonNode f : c.frames("EXEC")) assertFalse(f.toString().contains(other), f.toString());
        }
        assertTrue(visitor.execs().isEmpty());
        // The FIX inspector: a client's own messages and the reports of its own firm, nothing else.
        assertEquals(2, ca1.frames("FIX").size());
        assertEquals(2, ca2.frames("FIX").size());
        assertEquals(1, cb1.frames("FIX").size());
        assertEquals(2, cb2.frames("FIX").size());
        assertTrue(view.frames("FIX").isEmpty());
        assertTrue(visitor.frames("FIX").isEmpty());
    }

    /**
     * Two firms trade at random while one client keeps losing its connection. With holes in its seqs it never waits
     * for an event that is not its own, and it ends with the engine's open orders and the whole tape.
     */
    @Test
    void aClientThatReconnectsEndsWithExactlyItsOwnOrdersAndEveryTrade() throws Exception {
        start(true);
        String keyA = key(A, a1, true, true);
        Client steadyA = connect(keyA);
        Client steadyB = connect(key(B, b1, true, true));
        ReferenceClient view = new ReferenceClient();
        Client lossy = connect(keyA, view);
        Random random = new Random(7);
        int commands = 1;
        for (int i = 0; i < 400; i++) {
            trade(i % 2 == 0 ? steadyA : steadyB, random, i / 2);
            commands++;
            if (i % 80 == 79) {
                lossy.ws.abort();
                trade(steadyA, random, 1_000 + i);
                trade(steadyB, random, 1_000 + i);
                commands += 2;
                int applied = commands;
                await("more while it is away", () -> venue.pipeline().appliedSeq() == applied);
                String ask;
                synchronized (view) {
                    ask = view.reconnected();
                }
                Client back = connect(keyA, view);
                back.send(ask);
                for (int k = 0; k < 6; k++) trade(k % 2 == 0 ? steadyA : steadyB, random, 2_000 + i + k / 2);
                commands += 6;
                await("the resend", () -> !back.frames("RESEND_COMPLETE").isEmpty());
                lossy = back;
            }
        }
        int applied = commands;
        Client end = lossy;
        await("every command", () -> venue.pipeline().appliedSeq() == applied);
        await("the same orders as the firm's steady client", () -> steadyA.open().equals(end.open())
                && steadyA.trades().equals(end.trades()) && steadyB.trades().equals(end.trades()));
        assertOpenAsTheEngine(A, end.open());
        assertOpenAsTheEngine(B, steadyB.open());
        assertEquals(end.trades().stream().distinct().toList(), end.trades(), "no trade twice");
        assertTrue(end.trades().size() > 50, "a session that traded");
        long own = steadyA.frames("EXEC").size();
        assertTrue(own < published() - 50, "firm A got " + own + " of " + published() + " events: holes all through");
    }

    /** One random order or cancel; both firms draw their ids from the same small numbers. */
    private static void trade(Client c, Random random, int i) throws Exception {
        long id = 10 + i;
        if (random.nextInt(4) == 0 && i > 0) c.cancel(1_000_000 + i, 10 + random.nextInt(i));
        else c.limit(id, random.nextBoolean() ? "BUY" : "SELL", PX + 100 * random.nextInt(4), 1 + random.nextInt(20));
    }

    private void assertOpenAsTheEngine(long participant, Map<Long, Long> open) {
        List<Long> engine = new ArrayList<>();
        for (long id = 1; id < 3_000; id++) {
            if (venue.engine().hasOpenOrder(participant, id)) engine.add(id);
        }
        assertEquals(engine, new ArrayList<>(open.keySet()), "participant " + participant);
    }

    // ------------------------------------------------------------------ the open-orders snapshot (P24-0 F12)

    /**
     * Amendment e. A client connects, takes {@code /api/orders/open} while its orders are being filled and cancelled
     * and the Reporter is behind, and applies only the EXEC frames above the snapshot's seq. Wherever the snapshot
     * fell, it ends with the engine's open orders.
     */
    @Test
    void aSnapshotAndTheEventsAfterItGiveTheEnginesOpenOrders() throws Exception {
        start(true);
        report();
        String keyA = key(A, a1, true, true);
        Client firmA = connect(keyA);
        Client firmB = connect(key(B, b1, true, true));
        Random random = new Random(11);
        int commands = 1;
        for (int i = 0; i < 60; i++, commands++) trade(i % 2 == 0 ? firmA : firmB, random, i / 2);
        List<String> cuts = new ArrayList<>();
        for (int round = 1; round <= 5; round++) {
            // As a terminal: connect, hold what arrives, take the snapshot, then apply what came after it.
            ReferenceClient view = new ReferenceClient();
            view.reconnected();
            Client late = connect(keyA, view);
            for (int i = 0; i < 20; i++, commands++) trade(i % 2 == 0 ? firmA : firmB, random, 100 * round + i / 2);
            JsonNode snapshot = json(get("/api/orders/open", "Authorization", keyA));
            long publishedThen = published();
            for (int i = 20; i < 40; i++, commands++) trade(i % 2 == 0 ? firmA : firmB, random, 100 * round + i / 2);
            assertEquals(A, snapshot.path("participantId").asLong());
            assertFalse(snapshot.path("truncated").asBoolean());
            long asOf = snapshot.path("asOfOutboundSeq").asLong();
            cuts.add(asOf + " of " + publishedThen);
            synchronized (view) {
                view.startFrom(snapshot);
            }
            // The Reporter can be behind the connection, so the events between the two are asked for.
            late.send("{\"type\":\"RESEND\",\"fromSeq\":" + (asOf + 1) + "}");
            await("the resend", () -> !late.frames("RESEND_COMPLETE").isEmpty());
            int applied = commands;
            await("every command", () -> venue.pipeline().appliedSeq() == applied);
            await("both views of firm A to agree", () -> firmA.open().equals(late.open()));
            assertOpenAsTheEngine(A, late.open());
            for (JsonNode o : snapshot.path("orders")) assertEquals(a1, o.path("traderId").asLong());
        }
        System.out.println("OwnershipVenueTest: snapshots taken at outbound seqs " + cuts);
        // And once the Reporter has caught up the snapshot alone says the same.
        awaitCheckpoint(reporter, published());
        Map<Long, Long> rest = new TreeMap<>();
        JsonNode last = json(get("/api/orders/open", "Authorization", keyA));
        for (JsonNode o : last.path("orders")) rest.put(o.path("orderId").asLong(), o.path("remainingQuantity").asLong());
        assertEquals(firmA.open(), rest);
        assertEquals(published(), last.path("asOfOutboundSeq").asLong());
        assertFalse(rest.isEmpty());
    }

    // ------------------------------------------------------------------ the Reporter and the database

    /** From raw frames through gateway, journal and Reporter to the row; then the same from a replayed journal. */
    @Test
    void theTraderAndTheOwnerReachTheOrdersTable() throws Exception {
        start(true);
        report();
        connect(key(A, a1, true, true)).limit(7, "SELL", PX, 10);
        awaitPublished(2);
        connect(key(B, b2, true, true)).limit(7, "SELL", PX + 100, 5);
        awaitPublished(3);
        connect(key(A, a2, true, true)).limit(8, "BUY", PX, 4);
        awaitPublished(4);
        awaitCheckpoint(reporter, 4);
        List<String> expected = List.of("2 7 " + A + " " + a1 + " PARTIALLY_FILLED 4", "3 7 " + B + " " + b2 + " OPEN 0",
                "4 8 " + A + " " + a2 + " FILLED 4");
        String sql = "SELECT inbound_seq, order_id, participant_id, trader_id, status, cum_quantity FROM orders"
                + " ORDER BY inbound_seq";
        assertEquals(expected, ReporterHarness.rows(sql));

        // Restart by replay, with both 7s resting; the Reporter resumes and keeps them apart.
        for (Client c : clients) c.ws.abort();
        clients.clear();
        assertTrue(reporter.stop());
        server.stop();
        venue.close();
        RecoveryScenario.deleteTree(JournaledVenue.config(root).snapshotDir());
        start(true);
        assertEquals(4, venue.pipeline().replayedCommands());
        report();
        connect(key(B, b1, true, true)).cancel(20, 7);
        awaitPublished(5);
        awaitCheckpoint(reporter, 5);
        assertEquals(List.of(expected.get(0), "3 7 " + B + " " + b2 + " CANCELLED 0", expected.get(2)),
                ReporterHarness.rows(sql));
        assertEquals("3", TestDatabase.queryOne("SELECT order_inbound_seq FROM executions WHERE outbound_seq = 5"));

        // The whole journal again into an empty database gives the same rows.
        List<String> written = ReporterHarness.dump();
        assertTrue(reporter.stop());
        for (String table : List.of("executions", "order_audit", "candle", "orders")) TestDatabase.execute("DELETE FROM " + table);
        TestDatabase.execute("UPDATE reporter_checkpoint SET last_inbound_seq = 0, last_outbound_seq = 0");
        report();
        awaitCheckpoint(reporter, 5);
        assertEquals(written, ReporterHarness.dump());
    }

    /** As for a participant (P24-3): a trader the database lacks stops the Reporter, saying which and where. */
    @Test
    void anUnknownTraderStopsTheReporterNamingTheSeqAndTheId() {
        venue = JournaledVenue.create(root);
        OrderGateway gateway = venue.gateway();
        venue.startAndOpen(gateway);
        gateway.onFrame(FixMessages.limit(7, '1', "150.00", 10), A, 987_654L);
        report();
        ReporterHarness.awaitState(reporter, "FAILED");
        assertTrue(reporter.failure().contains("Inbound seq 2 (NEW, order 7) names trader 987654"), reporter.failure());
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM orders"));
        assertTrue(venue.pipeline().running(), "matching is unaffected");
    }

    // ------------------------------------------------------------------ /api

    private static final String DAY = "date=" + JournaledVenue.BUSINESS_DATE;
    private static final String STATEMENT = "/api/reports/statement?" + DAY + "&participantId=";

    /** One trade between the firms, reported; 6 of firm A's order 7 rest. */
    private void traded() throws Exception {
        report();
        connect(key(A, a1, true, true)).limit(7, "SELL", PX, 10);
        awaitPublished(2);
        connect(key(B, b1, true, true)).limit(8, "BUY", PX, 4);
        awaitPublished(3);
        awaitCheckpoint(reporter, 3);
    }

    @Test
    void enforcedTheApiAnswersForItsCaller() throws Exception {
        start(true);
        traded();
        String keyA = key(A, a1, true, true);
        String keyB = key(B, b1, true, true);
        String cookie = cookie(a2, "a2@a.test");
        for (String[] who : new String[][]{{"Authorization", keyA}, {"Cookie", cookie},
                {"Cookie", cookie, "Origin", ORIGIN}}) {
            assertEquals(1, json(get("/api/orders/open", who)).path("orders").size());
            assertEquals(A, json(get(STATEMENT + A, who)).path("participant").path("participantId").asLong());
            for (long other : new long[]{B, 1, 999_999}) {
                HttpResponse<String> r = get(STATEMENT + other, who);
                assertEquals(404, r.statusCode());
                assertEquals("{\"error\":\"NOT_FOUND\"}", r.body(), "the same for a participant that exists");
            }
        }
        assertEquals(0, json(get("/api/orders/open", "Authorization", keyB)).path("orders").size());
        // The key decides when a cookie comes with it.
        assertEquals(B, json(get("/api/orders/open", "Authorization", keyB, "Cookie", cookie)).path("participantId").asLong());

        // Signed out: the public routes, and nothing that is somebody's.
        String stale = "__Host-credo_session=" + auth.Tokens.newToken();
        for (String[] who : new String[][]{{}, {"Cookie", stale}, {"Cookie", "__Host-credo_session=short"}}) {
            assertEquals(401, get("/api/orders/open", who).statusCode());
            assertEquals(401, get(STATEMENT + A, who).statusCode());
            JsonNode trades = json(get("/api/trades?" + DAY, who)).path("trades");
            assertEquals(1, trades.size());
            assertEquals(List.of("outboundSeq", "tradeId", "timestamp", "symbol", "price", "quantity", "aggressorSide"),
                    names(trades.get(0)));
            assertEquals(1, json(get("/api/reports/daily?" + DAY, who)).path("symbols").size());
            assertEquals(200, get("/api/reports/volume?from=20261101&to=20261107", who).statusCode());
            assertEquals(200, get("/api/candles?symbol=ASML&" + DAY, who).statusCode());
        }
        // A credential that is presented and wrong is an error on a route that asks who is calling.
        assertEquals(401, get("/api/orders/open", "Authorization", "Bearer nonsense").statusCode());
        assertEquals(401, get("/api/orders/open", "Authorization", keyA + "x").statusCode());
        assertEquals(403, get("/api/orders/open", "Authorization", key(A, a1, true, false)).statusCode());
        assertEquals(403, get("/api/orders/open", "Cookie", cookie, "Origin", "https://evil.example").statusCode());
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** Amendment d: reading reports counts as using the session, as an open channel does. */
    @Test
    void readingReportsKeepsASessionFromIdling() throws Exception {
        start(true);
        report();
        String cookie = cookie(a2, "a2@a.test");
        for (int i = 0; i < 4; i++) {
            now += 20 * 60 * 1_000_000_000L;   // past the 30 minute idle limit between the first and the last
            assertEquals(200, get("/api/orders/open", "Cookie", cookie).statusCode());
            assertEquals(Long.toString(now), TestDatabase.queryOne("SELECT max(last_seen_ts) FROM auth_session"));
        }
        now += 31 * 60 * 1_000_000_000L;
        assertEquals(401, get("/api/orders/open", "Cookie", cookie).statusCode());
    }

    /** The caller lane is one connection however many ask, opened by the first that has a credential. */
    @Test
    void theCallerLaneHoldsOneConnection() throws Exception {
        start(true);
        report();
        String key = key(A, a1, true, true);
        get("/api/trades?" + DAY, "Authorization", key);
        get("/api/orders/open");
        assertEquals(0, authConnections.get(), "a public route and a signed-out caller need none");
        for (int i = 0; i < 20; i++) assertEquals(200, get("/api/orders/open", "Authorization", key).statusCode());
        assertEquals(1, authConnections.get());
    }

    @Test
    void whenTheCallerCannotBeFoundTheAnswerIs503() throws Exception {
        Database closed = new Database(TestDatabase.UNREACHABLE_URL, "nobody", "nothing", TestDatabase.FAST);
        start(true, closed::connect);
        HttpResponse<String> r = get("/api/orders/open", "Authorization", key(A, a1, true, true));
        assertEquals(503, r.statusCode());
        assertTrue(r.headers().firstValue("retry-after").isPresent());
        assertEquals(401, get("/api/orders/open").statusCode(), "signed out needs no database");
    }

    /** As live: whatever is presented the caller is participant 1, and finding that out needs no database. */
    @Test
    void notEnforcedEveryApiCallerIsTheHouse() throws Exception {
        start(false);
        report();
        connect(null).limit(7, "SELL", PX, 10);
        awaitPublished(2);
        connect(null).limit(8, "BUY", PX, 4);
        awaitPublished(3);
        awaitCheckpoint(reporter, 3);
        String key = key(A, a1, true, true);
        for (String[] who : new String[][]{{}, {"Authorization", key}, {"Authorization", "Bearer nonsense"},
                {"Origin", "https://evil.example"}}) {
            JsonNode open = json(get("/api/orders/open", who));
            assertEquals(1, open.path("participantId").asLong());
            assertEquals(1, open.path("orders").size());
            assertTrue(open.path("orders").get(0).path("traderId").isNull());
            assertEquals(200, get(STATEMENT + 1, who).statusCode());
            assertEquals(404, get(STATEMENT + A, who).statusCode());
            assertEquals(1, json(get("/api/trades?" + DAY, who)).path("trades").size());
            assertEquals(200, get("/api/reports/daily?" + DAY, who).statusCode());
        }
        assertEquals(0, authConnections.get());
    }
}
