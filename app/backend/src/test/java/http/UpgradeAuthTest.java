package http;

import auth.AuthCounters;
import auth.AuthLimiter;
import auth.AuthService;
import auth.AuthSettings;
import auth.PasswordHasher;
import auth.Tokens;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.Database;
import db.RequiresTestDatabase;
import db.TestDatabase;
import event.OrderEventType;
import gateway.OrderGateway;
import integration.JournaledVenue;
import net.AccessControl;
import net.ResendService;
import net.WebSocketServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import publisher.ExecutionFrames;
import publisher.WebSocketPublisher;
import session.VenueStartup;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The authenticated upgrade over real sockets, in front of a journaled venue and {@code exchange_test} (P24-3):
 * every row of the upgrade table with sign-in enforced and not, who the journaled commands then belong to, what a
 * channel without the right to trade gets, and when an open channel is closed.
 */
@RequiresTestDatabase
class UpgradeAuthTest {

    private static final long AWAIT_MS = 15_000L;
    private static final String ORIGIN = "http://localhost:5173";
    private static final String FOREIGN = "https://evil.example";
    private static final String PASSWORD = "trader password long";
    private static final long FIRM = 5_001L;
    private static final long OTHER_FIRM = 5_002L;
    private static final long PRICE = 1_500_000L;
    private static final long HOUR = 3_600_000_000_000L;
    private static final int UNAUTHORIZED = 4401;

    @TempDir
    Path root;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final List<Client> clients = new ArrayList<>();
    private final AtomicInteger databaseConnections = new AtomicInteger();

    /** What the engine was handed: order id to {participant, trader}. */
    private final Map<Long, long[]> owners = new ConcurrentHashMap<>();

    private volatile long now = 1_797_483_600L * 1_000_000_000L;
    private JournaledVenue venue;
    private WebSocketServer server;
    private AuthService service;
    private UpgradeAuth upgrades;

    private long trader;
    private long viewer;
    private long otherTrader;

    @BeforeEach
    void participants() {
        TestDatabase.cleanAndMigrate();
        trader = trader(FIRM, "t@firm.test", "TRADER");
        viewer = trader(FIRM, "v@firm.test", "VIEWER");
        otherTrader = trader(OTHER_FIRM, "o@other.test", "TRADER");
    }

    @AfterEach
    void stop() throws Exception {
        for (Client c : clients) c.ws.abort();
        if (server != null) server.stop();
        if (venue != null) venue.close();
    }

    private static long trader(long firm, String email, String role) {
        if ("0".equals(TestDatabase.queryOne("SELECT count(*) FROM participant WHERE participant_id = " + firm))) {
            TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                            + " status, created_ts) VALUES (" + firm + ", 'Firm " + firm
                            + "', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                    "INSERT INTO account (participant_id) VALUES (" + firm + ")");
        }
        TestDatabase.execute("INSERT INTO trader (participant_id, email, display_name, role, status, created_ts) VALUES ("
                + firm + ", '" + email + "', '" + email + "', '" + role + "', 'ACTIVE', 1)");
        return Long.parseLong(TestDatabase.queryOne("SELECT max(trader_id) FROM trader"));
    }

    // ------------------------------------------------------------------ the venue

    private static AuthSettings settings(boolean enforced) {
        AuthSettings d = AuthSettings.defaults();
        return new AuthSettings(enforced, d.allowedOrigins(), d.sessionIdleNanos(), d.sessionMaxNanos(),
                d.adminIdleNanos(), d.adminMaxNanos(), d.demoIdleNanos(), d.demoMaxNanos(), d.demoPerHour(),
                d.setupLinkTtlNanos(), d.loginPerMinute(), d.loginBurst(), d.emailPerMinute(), d.emailBurst(),
                d.publicPerSecond(), d.publicBurst(), d.lockoutFailures(), d.lockoutNanos());
    }

    private void start(boolean enforced) throws Exception {
        start(enforced, TestDatabase.database()::connect, null);
    }

    private void start(boolean enforced, ApiService.ConnectionSource database, AccessControl access) throws Exception {
        AuthSettings settings = settings(enforced);
        service = new AuthService(settings, new PasswordHasher(64, 1, 1), () -> now, new AuthCounters(enforced));
        AuthRoutes routes = new AuthRoutes(service, new AuthLimiter(settings), () -> {
            databaseConnections.incrementAndGet();
            return database.connect();
        });
        assertEquals(enforced, ((UpgradeAuth) routes.upgrades()).hasLane());
        upgrades = (UpgradeAuth) routes.upgrades();
        venue = JournaledVenue.create(root, command -> {
            if (command.eventType == OrderEventType.NEW_ORDER || command.eventType == OrderEventType.CANCEL_ORDER) {
                owners.put(command.orderId, new long[]{command.participantId, command.traderId});
            }
        });
        OrderGateway gateway = venue.gateway();
        ResendService resend = new ResendService(venue.pipeline().outboundHistory(), new ExecutionFrames());
        server = new WebSocketServer(0, gateway, () -> now, resend, venue.pipeline(), null, null, access, null, routes);
        WebSocketPublisher publisher = new WebSocketPublisher(server.getChannelGroup(), server.getBookFrameCache(),
                server.participants());
        venue.outbound().handleEventsWith(publisher.executionHandler());
        venue.snapshots().handleEventsWith(publisher.snapshotHandler());
        VenueStartup.start(venue.config(), venue.pipeline(), server, gateway, JournaledVenue.CLOCK);
    }

    // ------------------------------------------------------------------ credentials

    private interface SqlCall<T> {
        T run(Connection c) throws SQLException;
    }

    /** On the test's own connection, never the venue's. */
    private static <T> T db(SqlCall<T> call) {
        try (Connection c = TestDatabase.database().connect()) {
            return call.run(c);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A signed-in session's cookie header, the password set through a setup link. */
    private String session(long traderId, String email) {
        AuthService.IssuedLink link = db(c -> service.issueSetupLink(c, traderId, 0L, "RESET", 0L, traderId, "test"));
        db(c -> service.setup(c, link.token(), PASSWORD));
        return login(email);
    }

    private String login(String email) {
        return cookie(db(c -> service.login(c, email, PASSWORD, null, "test")).token());
    }

    private static String cookie(String token) {
        return "__Host-credo_session=" + token;
    }

    private AuthService.IssuedApiKey key(long firm, long traderId, boolean trade, boolean read) {
        return db(c -> service.issueApiKey(c, firm, traderId, "test", trade, read, 0L, "test"));
    }

    private static String bearer(AuthService.IssuedApiKey key) {
        return "Bearer " + key.key();
    }

    // ------------------------------------------------------------------ clients

    private CompletableFuture<WebSocket> attempt(Client client, String origin, String cookie, String authorization) {
        WebSocket.Builder b = http.newWebSocketBuilder();
        if (origin != null) b.header("Origin", origin);
        if (cookie != null) b.header("Cookie", cookie);
        if (authorization != null) b.header("Authorization", authorization);
        return b.buildAsync(URI.create("ws://127.0.0.1:" + server.boundPort() + "/ws"), client);
    }

    private Client connect(String origin, String cookie, String authorization) throws Exception {
        Client c = new Client();
        c.ws = attempt(c, origin, cookie, authorization).get(AWAIT_MS, TimeUnit.MILLISECONDS);
        clients.add(c);
        return c;
    }

    private HttpResponse<?> refused(String origin, String cookie, String authorization) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> attempt(new Client(), origin, cookie,
                authorization).get(AWAIT_MS, TimeUnit.MILLISECONDS));
        return assertInstanceOf(WebSocketHandshakeException.class, e.getCause()).getResponse();
    }

    private void assertRefused(int status, String origin, String cookie, String authorization) {
        assertEquals(status, refused(origin, cookie, authorization).statusCode());
    }

    private JsonNode auth() {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.boundPort() + "/health")).build(),
                    HttpResponse.BodyHandlers.ofString());
            return mapper.readTree(r.body()).path("auth");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private int post(String path, String cookie) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.boundPort() + path))
                .header("Origin", ORIGIN).header("Content-Type", "application/json").header("Cookie", cookie)
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    /** Makes the venue check its open channels now: a sign-out of a session that does not exist. */
    private void recheck() throws Exception {
        assertEquals(204, post("/auth/logout", cookie(Tokens.newToken())));
    }

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MS);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("Timed out waiting for " + what);
            LockSupport.parkNanos(2_000_000L);
        }
    }

    /** Sends a NEW that claims to be someone else, and checks whose command the engine was handed. */
    private void assertTradesAs(Client client, long orderId, long participantId, long traderId) {
        client.send("{\"type\":\"NEW\",\"clOrdId\":" + orderId + ",\"side\":\"BUY\",\"price\":" + PRICE + ",\"qty\":10,"
                + "\"symbol\":\"ASML\",\"participantId\":777,\"traderId\":888,\"ownerParticipantId\":777}");
        await("order " + orderId, () -> owners.containsKey(orderId));
        assertArrayEquals(new long[]{participantId, traderId}, owners.get(orderId));
    }

    /** A NEW and a CANCEL are refused to their sender, with no seq, and nothing reaches the journal. */
    private void assertMayNotTrade(Client client, long orderId) {
        long journaled = venue.pipeline().journaledSeq();
        client.send("{\"type\":\"NEW\",\"clOrdId\":" + orderId + ",\"side\":\"BUY\",\"price\":" + PRICE
                + ",\"qty\":10,\"symbol\":\"ASML\"}");
        client.send("{\"type\":\"CANCEL\",\"clOrdId\":" + (orderId + 1) + ",\"origClOrdId\":1}");
        await("two refusals", () -> client.frames("EXEC").size() == 2);
        for (JsonNode refusal : client.frames("EXEC")) {
            assertEquals("ORDER_REJECTED", refusal.path("execType").asText());
            assertTrue(refusal.path("seq").isMissingNode(), refusal.toString());
        }
        assertTrue(client.frames("FIX").isEmpty(), "no echo of an order that was never sent");
        assertEquals(journaled, venue.pipeline().journaledSeq());
        assertFalse(owners.containsKey(orderId));
        assertFalse(owners.containsKey(orderId + 1));
    }

    // ------------------------------------------------------------------ not enforced (live until S9)

    /** Amendment b: whatever is presented, the channel is the house and the database is never asked. */
    @Test
    void notEnforcedEveryChannelIsTheHouseAndNoDatabaseConnectionIsEverOpened() throws Exception {
        start(false);
        String cookie = session(trader, "t@firm.test");
        String key = bearer(key(FIRM, trader, true, true));
        String[][] presented = {
                {null, null, null}, {ORIGIN, null, null},
                {ORIGIN, cookie, null}, {null, cookie, null}, {ORIGIN, cookie(Tokens.newToken()), null},
                {null, null, key}, {ORIGIN, null, key}, {null, null, "Bearer nonsense"},
                {ORIGIN, cookie, key}, {null, cookie, key},
                {FOREIGN, null, null}, {FOREIGN, cookie, key},
        };
        long id = 100L;
        for (String[] p : presented) assertTradesAs(connect(p[0], p[1], p[2]), id++, 1L, -1L);
        assertEquals(0, databaseConnections.get(), "no upgrade opened a database connection");
        JsonNode a = auth();
        assertFalse(a.path("enforced").asBoolean());
        assertEquals(presented.length, a.path("upgrades").path("house").asInt());
        assertEquals(2, a.path("foreignOrigins").asInt(), "counted, and let in");
        assertEquals(0, a.path("authenticatedChannels").asInt());
        for (String other : List.of("session", "key", "public", "refused", "unavailable")) {
            assertEquals(0, a.path("upgrades").path(other).asInt(), other);
        }
    }

    // ------------------------------------------------------------------ enforced: the table

    @Test
    void enforcedAChannelActsForItsSessionOrKey() throws Exception {
        start(true);
        String cookie = session(trader, "t@firm.test");
        AuthService.IssuedApiKey other = key(OTHER_FIRM, otherTrader, true, true);
        assertTradesAs(connect(ORIGIN, cookie, null), 1L, FIRM, trader);
        assertTradesAs(connect(null, null, bearer(other)), 2L, OTHER_FIRM, otherTrader);   // as the bots, from S9
        assertTradesAs(connect(ORIGIN, null, bearer(other)), 3L, OTHER_FIRM, otherTrader);
        assertTradesAs(connect(ORIGIN, cookie, bearer(other)), 4L, OTHER_FIRM, otherTrader);   // the key decides
        assertTradesAs(connect(null, cookie, "bearer " + other.key()), 5L, OTHER_FIRM, otherTrader);
        assertTradesAs(connect(ORIGIN, cookie, "Basic dTpw"), 6L, FIRM, trader);   // not a key: ignored
        JsonNode a = auth();
        assertEquals(2, a.path("upgrades").path("session").asInt());
        assertEquals(4, a.path("upgrades").path("key").asInt());
        assertEquals(6, a.path("authenticatedChannels").asInt());
        assertEquals(0, a.path("channelsClosed").asInt());
    }

    @Test
    void enforcedAForeignOriginOrABadKeyIsRefused() throws Exception {
        start(true);
        String cookie = session(trader, "t@firm.test");
        AuthService.IssuedApiKey good = key(FIRM, trader, true, true);
        AuthService.IssuedApiKey revoked = key(FIRM, trader, true, true);
        assertEquals(true, db(c -> service.revokeApiKey(c, revoked.keyId(), 0L, trader, "test")));

        assertRefused(403, FOREIGN, null, null);   // amendment f: no credential changes nothing
        assertRefused(403, FOREIGN, cookie, null);
        assertRefused(403, FOREIGN, null, bearer(good));
        assertRefused(403, "null", null, null);
        assertRefused(403, null, cookie, null);
        assertEquals(0, databaseConnections.get(), "all of it decided before the database");

        assertRefused(401, null, null, bearer(revoked));
        assertRefused(401, null, null, "Bearer " + good.keyId() + "." + Tokens.newToken());
        assertRefused(401, null, null, "Bearer nonsense");
        assertRefused(401, null, null, "Bearer");
        assertRefused(401, ORIGIN, cookie, "Bearer nonsense");   // a bad key is not rescued by a good cookie
        JsonNode a = auth();
        assertEquals(10, a.path("upgrades").path("refused").asInt());
        assertEquals(4, a.path("foreignOrigins").asInt());
        assertEquals(0, server.getChannelGroup().size());
    }

    @Test
    void enforcedASignedOutVisitorGetsMarketDataAndMayNotTradeOrResend() throws Exception {
        start(true);
        Client nothing = connect(null, null, null);
        Client browser = connect(ORIGIN, null, null);
        Client stale = connect(ORIGIN, cookie(Tokens.newToken()), null);
        Client garbled = connect(ORIGIN, cookie("short"), null);
        long id = 10L;
        for (Client c : List.of(nothing, browser, stale, garbled)) {
            assertMayNotTrade(c, id);
            id += 2;
            c.send("{\"type\":\"RESEND\",\"fromSeq\":1}");
            await("the RESEND refusal", () -> !c.frames("RESEND_REJECTED").isEmpty());
            assertEquals("UNAUTHENTICATED", c.frames("RESEND_REJECTED").get(0).path("reason").asText());
        }
        assertEquals(4, auth().path("upgrades").path("public").asInt());

        // Market data still reaches them: a trader's order moves the book.
        assertTradesAs(connect(null, null, bearer(key(FIRM, trader, true, true))), 90L, FIRM, trader);
        await("a BOOK", () -> !nothing.frames("BOOK").isEmpty());
    }

    @Test
    void aViewerAndAReadOnlyKeyMayNotTrade() throws Exception {
        start(true);
        assertMayNotTrade(connect(ORIGIN, session(viewer, "v@firm.test"), null), 20L);
        assertMayNotTrade(connect(null, null, bearer(key(FIRM, trader, false, true))), 30L);
        assertMayNotTrade(connect(null, null, bearer(key(FIRM, viewer, true, true))), 40L);
        assertEquals(3, auth().path("authenticatedChannels").asInt());
    }

    // ------------------------------------------------------------------ the lane

    @Test
    void aFullLaneAnswers503WithRetryAfterAndAClientThatGaveUpLeavesNothingBehind() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AccessControl access = new AccessControl(new AccessControl.Limits(10, 30, 10, 30, 20, 100, 5_000, 200, 100, 64,
                List.of(), List.of()));
        start(true, () -> {
            entered.countDown();
            try {
                assertTrue(release.await(AWAIT_MS, TimeUnit.MILLISECONDS));
            } catch (InterruptedException e) {
                throw new SQLException(e);
            }
            return TestDatabase.database().connect();
        }, access);
        String key = bearer(key(FIRM, trader, true, true));
        List<java.net.Socket> held = new ArrayList<>();
        try {
            // Raw sockets, so they can be dropped while the venue still holds their upgrades.
            for (int i = 0; i < UpgradeAuth.MAX_PENDING; i++) held.add(rawUpgrade(key));
            assertTrue(entered.await(AWAIT_MS, TimeUnit.MILLISECONDS));
            await("a full lane", () -> upgrades.pending() == UpgradeAuth.MAX_PENDING);
            HttpResponse<?> busy = refused(null, null, key);
            assertEquals(503, busy.statusCode());
            assertTrue(busy.headers().firstValue("retry-after").isPresent());
            // Signed-out visitors and refusals need no lane.
            connect(ORIGIN, null, null);
            assertRefused(403, FOREIGN, null, key);
        } finally {
            for (java.net.Socket s : held) s.close();
            release.countDown();
        }
        await("every held upgrade to be let go", () -> auth().path("upgrades").path("key").asInt() == held.size()
                && auth().path("authenticatedChannels").asInt() == 0 && server.getChannelGroup().size() == 1);
        assertEquals(1, auth().path("upgrades").path("unavailable").asInt());
        assertTradesAs(connect(null, null, key), 1L, FIRM, trader);
    }

    private java.net.Socket rawUpgrade(String authorization) throws Exception {
        java.net.Socket s = new java.net.Socket("127.0.0.1", server.boundPort());
        s.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"
                + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nAuthorization: "
                + authorization + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        s.getOutputStream().flush();
        return s;
    }

    @Test
    void anUnreachableDatabaseAnswers503ButSignedOutVisitorsStillConnect() throws Exception {
        Database closed = new Database(TestDatabase.UNREACHABLE_URL, "nobody", "nothing", TestDatabase.FAST);
        start(true, closed::connect, null);
        assertRefused(503, ORIGIN, cookie(Tokens.newToken()), null);
        connect(ORIGIN, null, null);
        assertEquals(1, auth().path("upgrades").path("unavailable").asInt());
    }

    @Test
    void aRefusedUpgradeGivesItsConnectionSlotBack() throws Exception {
        // One connection per client: a slot kept by a refusal would refuse everything after it.
        start(true, TestDatabase.database()::connect, new AccessControl(new AccessControl.Limits(10, 30, 10, 30, 20,
                100, 5_000, 200, 1, 64, List.of(), List.of())));
        for (int i = 0; i < 3; i++) {
            int status = refused(null, null, "Bearer nonsense").statusCode();
            assertEquals(401, status);
            await("the slot", () -> accessConnections() == 0);
        }
        connect(null, null, null);
        assertRefused(503, null, null, null);   // the cap itself still holds
    }

    private int accessConnections() {
        try {
            return mapper.readTree(http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.boundPort()
                    + "/health")).build(), HttpResponse.BodyHandlers.ofString()).body())
                    .path("access").path("connections").path("public").asInt(-1);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    // ------------------------------------------------------------------ the end of an open channel

    @Test
    void signingOutClosesThatSessionsChannelsAndNoOthers() throws Exception {
        start(true);
        String first = session(trader, "t@firm.test");
        String second = login("t@firm.test");   // the same trader on another machine
        Client a = connect(ORIGIN, first, null);
        Client b = connect(ORIGIN, first, null);
        Client c = connect(ORIGIN, second, null);
        Client d = connect(null, null, bearer(key(FIRM, trader, true, true)));
        Client e = connect(ORIGIN, null, null);

        assertEquals(204, post("/auth/logout", first));
        await("both channels to close", () -> a.closeCode.get() == UNAUTHORIZED && b.closeCode.get() == UNAUTHORIZED);
        await("the counts", () -> auth().path("authenticatedChannels").asInt() == 2);
        assertEquals(2, auth().path("channelsClosed").asInt());
        assertTradesAs(c, 1L, FIRM, trader);
        assertTradesAs(d, 2L, FIRM, trader);
        assertEquals(-1, e.closeCode.get());
    }

    @Test
    void aRevokedKeyADisabledTraderAndAChangedRoleCloseTheirChannels() throws Exception {
        start(true);
        AuthService.IssuedApiKey revoked = key(FIRM, trader, true, true);
        AuthService.IssuedApiKey kept = key(FIRM, trader, true, true);
        Client a = connect(null, null, bearer(revoked));
        Client b = connect(null, null, bearer(kept));
        Client c = connect(ORIGIN, session(otherTrader, "o@other.test"), null);
        assertEquals(true, db(x -> service.revokeApiKey(x, revoked.keyId(), 0L, trader, "test")));
        TestDatabase.execute("UPDATE trader SET status = 'DISABLED' WHERE trader_id = " + otherTrader);
        recheck();
        await("the revoked key's channel", () -> a.closeCode.get() == UNAUTHORIZED);
        await("the disabled trader's channel", () -> c.closeCode.get() == UNAUTHORIZED);
        assertTradesAs(b, 1L, FIRM, trader);

        TestDatabase.execute("UPDATE trader SET role = 'VIEWER' WHERE trader_id = " + trader);
        recheck();
        await("the channel whose right to trade ended", () -> b.closeCode.get() == UNAUTHORIZED);
        assertMayNotTrade(connect(null, null, bearer(kept)), 50L);
    }

    @Test
    void anOpenChannelKeepsItsSessionFromIdlingUntilTheAbsoluteLimit() throws Exception {
        start(true);
        Client a = connect(ORIGIN, session(trader, "t@firm.test"), null);
        long opened = now;
        // Past the 30 minute idle limit several times over, checked every 20 minutes.
        for (int i = 0; i < 6; i++) {
            now += HOUR / 3;
            long at = now;
            recheck();
            await("the idle time to be refreshed", () -> Long.toString(at).equals(
                    TestDatabase.queryOne("SELECT max(last_seen_ts) FROM auth_session")));
        }
        assertTradesAs(a, 1L, FIRM, trader);
        now = opened + settings(true).sessionMaxNanos();
        recheck();
        await("the absolute limit to close it", () -> a.closeCode.get() == UNAUTHORIZED);
    }

    // ------------------------------------------------------------------ the wire

    /** The owner is journaled and recorded, and never sent. */
    @Test
    void theExecFrameDoesNotNameTheOwner() throws Exception {
        start(true);
        Client a = connect(null, null, bearer(key(FIRM, trader, true, true)));
        assertTradesAs(a, 1L, FIRM, trader);
        await("the accept", () -> !a.frames("EXEC").isEmpty());
        JsonNode exec = a.frames("EXEC").get(0);
        assertEquals("ORDER_ACCEPTED", exec.path("execType").asText());
        TreeSet<String> names = new TreeSet<>();
        exec.fieldNames().forEachRemaining(names::add);
        assertFalse(names.stream().anyMatch(n -> n.toLowerCase().contains("owner") || n.toLowerCase().contains("trader")
                || n.toLowerCase().contains("reason")), names.toString());
        assertEquals(-1L, exec.path("aggressorParticipantId").asLong(), "as before: participants on fills only");
        assertFalse(exec.toString().contains(Long.toString(FIRM)), exec.toString());
    }

    /** One client: keeps every frame it got and its close code. */
    private final class Client implements WebSocket.Listener {
        volatile WebSocket ws;
        final AtomicInteger closeCode = new AtomicInteger(-1);
        private final List<JsonNode> frames = new CopyOnWriteArrayList<>();
        private final StringBuilder partial = new StringBuilder();

        void send(String json) {
            try {
                ws.sendText(json, true).get(AWAIT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                throw new AssertionError("could not send " + json, e);
            }
        }

        List<JsonNode> frames(String type) {
            return frames.stream().filter(f -> type.equals(f.path("type").asText())).toList();
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                try {
                    frames.add(mapper.readTree(partial.toString()));
                } catch (Exception e) {
                    throw new AssertionError(e);
                } finally {
                    partial.setLength(0);
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeCode.set(statusCode);
            return null;
        }
    }
}
