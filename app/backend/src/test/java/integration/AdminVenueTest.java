package integration;

import auth.AuthCounters;
import auth.AuthLimiter;
import auth.AuthService;
import auth.AuthSettings;
import auth.Base32;
import auth.PasswordHasher;
import auth.Totp;
import clearing.Clearing;
import clearing.ClearingTiming;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.ExchangeConfig;
import db.RequiresTestDatabase;
import db.TestDatabase;
import gateway.OrderGateway;
import http.AuthRoutes;
import http.ManagementRoutes;
import net.ResendService;
import net.WebSocketServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import publisher.ExecutionFrames;
import publisher.WebSocketPublisher;
import reporter.Reporter;
import risk.RiskLoader;
import risk.RiskStage;
import session.SessionController;
import session.VenueStartup;
import util.VenueStatus;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static integration.ReporterHarness.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Admin actions reaching a running venue with sign-in enforced (P24-7a): deposits around a close and the real
 * clearing, limits in the stage, and channels closed by a revoke or a disable. Everything is done over HTTP.
 */
@RequiresTestDatabase
class AdminVenueTest {

    private static final long PX = 1_500_000L;
    private static final int DAY = JournaledVenue.BUSINESS_DATE;
    private static final long NOW = 1_797_483_600L * 1_000_000_000L;
    private static final long AWAIT_MS = 10_000L;

    @TempDir
    Path root;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private JournaledVenue venue;
    private WebSocketServer server;
    private SessionController sessions;
    private AuthService service;
    private RiskStage stage;
    private RiskLoader loader;
    private String cookie;
    private long firm;
    private long trader;
    /** What the admin API is told of the session; null for the venue's own word. */
    private volatile Long staleWord;

    @BeforeEach
    void start() throws Exception {
        TestDatabase.cleanAndMigrate();
        Map<String, String> env = TestDatabase.venueEnvironment();
        env.put("AUTH_ENFORCED", "true");
        ExchangeConfig config = JournaledVenue.config(root, env);
        AuthSettings settings = config.authSettings();
        service = new AuthService(settings, new PasswordHasher(64, 1, 1), () -> NOW, new AuthCounters(true));
        AuthRoutes routes = new AuthRoutes(service, new AuthLimiter(settings), TestDatabase.database()::connect);
        venue = JournaledVenue.create(root);
        stage = venue.riskStage(() -> PX);
        OrderGateway gateway = JournaledVenue.gateway(stage, () -> NOW);
        LongSupplier word = () -> staleWord != null ? staleWord : venue.pipeline().session();
        ManagementRoutes management = routes.management(word);
        server = new WebSocketServer(0, gateway, () -> NOW, new ResendService(venue.pipeline().outboundHistory(),
                new ExecutionFrames()), venue.pipeline(), null, null, null, null, routes, management);
        WebSocketPublisher publisher = new WebSocketPublisher(server.getChannelGroup(), server.getBookFrameCache(),
                server.participants());
        venue.outbound().handleEventsWith(publisher.executionHandler());
        venue.snapshots().handleEventsWith(publisher.snapshotHandler());
        sessions = VenueStartup.start(venue.config(), venue.pipeline(), server, gateway, JournaledVenue.CLOCK);
        loader = RiskLoader.forVenue(config, stage, venue.pipeline().exposureHistory(), System::nanoTime);
        loader.start();
        management.onRiskChanged(loader::refresh);
        await("the accounts", () -> "READY".equals(stage.state()));

        try (Connection c = TestDatabase.database().connect()) {
            c.setAutoCommit(false);
            AuthService.IssuedLink link = service.bootstrapAdmin(c, "ops@credo.test", "Ops");
            byte[] seed = Base32.decode(service.setup(c, link.token(), "admin password long").secret());
            service.enrolTotp(c, link.token(), Totp.text(seed, Totp.step(NOW)), "test");
            cookie = "__Host-credo_admin=" + service.adminLogin(c, "ops@credo.test", "admin password long",
                    Totp.text(seed, Totp.step(NOW) + 1), null, "test").token();
        }
        JsonNode p = post(201, "participants", "{\"name\":\"Firm\",\"kind\":\"FIRM\",\"trader\":{\"displayName\":\"Bot\",\"role\":\"TRADER\"}}");
        firm = p.path("participantId").asLong();
        trader = p.path("trader").path("traderId").asLong();
    }

    @AfterEach
    void stop() throws Exception {
        if (loader != null) loader.close();
        if (server != null) server.stop();
        if (venue != null) venue.close();
    }

    private JsonNode post(int status, String path, String body) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.boundPort()
                            + "/api/admin/" + path)).header("Origin", "http://localhost:5173")
                    .header("Content-Type", "application/json").header("Cookie", cookie)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(status, r.statusCode(), r.body());
            return mapper.readTree(r.body());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private int deposit(long shares) {
        return post(201, "participants/" + firm + "/ledger", "{\"requestId\":\"" + UUID.randomUUID()
                + "\",\"kind\":\"CASH_DEPOSIT\",\"amount\":" + shares * PX + "}").path("businessDate").asInt();
    }

    private String key() {
        return post(201, "participants/" + firm + "/keys", "{\"traderId\":" + trader
                + ",\"label\":\"bot\",\"trade\":true,\"read\":true}").path("key").asText();
    }

    private final class Client implements WebSocket.Listener {
        final List<String> seen = new CopyOnWriteArrayList<>();
        final StringBuilder part = new StringBuilder();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        WebSocket ws;
        long id = 1L;

        @Override
        public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                seen.add(part.toString());
                part.setLength(0);
            }
            w.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
            closed.complete(code);
            return null;
        }

        /** What the venue says to a bid for {@code shares} at PX; an accepted one is cancelled again. */
        String bid(long shares) {
            long mine = id++;
            String key = "\"orderId\":" + mine + ",";
            try {
                ws.sendText("{\"type\":\"NEW\",\"clOrdId\":" + mine + ",\"side\":\"BUY\",\"price\":" + PX + ",\"qty\":" + shares
                        + ",\"symbol\":\"ASML\"}", true).get(AWAIT_MS, TimeUnit.MILLISECONDS);
                await("an answer", () -> seen.stream().anyMatch(f -> f.contains(key) && f.contains("ORDER_")));
                for (String f : seen) {
                    if (f.contains(key) && f.contains("ORDER_REJECTED")) return mapper.readTree(f).path("reason").asText();
                }
                ws.sendText("{\"type\":\"CANCEL\",\"clOrdId\":" + id++ + ",\"origClOrdId\":" + mine + "}", true)
                        .get(AWAIT_MS, TimeUnit.MILLISECONDS);
                await("its cancel", () -> seen.stream().anyMatch(f -> f.contains(key) && f.contains("ORDER_CANCELLED")));
                return "OK";
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }

    private Client connect(String key) throws Exception {
        Client c = new Client();
        c.ws = http.newWebSocketBuilder().header("Authorization", "Bearer " + key)
                .buildAsync(URI.create("ws://127.0.0.1:" + server.boundPort() + "/ws"), c).get(AWAIT_MS, TimeUnit.MILLISECONDS);
        return c;
    }

    /** The firm can buy exactly {@code shares} at PX. */
    private void assertWallet(Client c, long shares) {
        await(shares + " shares of cash", () -> "OK".equals(c.bid(shares)));
        assertEquals("BUYING_POWER", c.bid(shares + 1L));
    }

    @Test
    void aNewFirmADepositAndALimitReachTheRunningStage() throws Exception {
        Client c = connect(key());
        assertEquals("BUYING_POWER", c.bid(1L));
        assertEquals(DAY, deposit(20L));
        assertWallet(c, 20L);
        post(200, "participants/" + firm + "/limits", "{\"maxOrderQuantity\":5,\"maxOrderNotional\":null,"
                + "\"priceCollarBps\":null,\"maxOpenOrders\":null,\"maxPosition\":null}");
        await("the limit", () -> "ORDER_SIZE".equals(c.bid(6L)));
        assertEquals("OK", c.bid(5L));
        post(200, "participants/" + firm + "/limits", "{\"maxOrderQuantity\":null,\"maxOrderNotional\":null,"
                + "\"priceCollarBps\":null,\"maxOpenOrders\":null,\"maxPosition\":null}");
        await("the default again", () -> "OK".equals(c.bid(20L)));
    }

    @Test
    void aRevokeARoleAndADisableCloseTheirChannels() throws Exception {
        String key = key();
        Client c = connect(key);
        post(200, "traders/" + trader + "/trading-right", "{\"allowed\":false}");
        assertEquals(4401, c.closed.get(AWAIT_MS, TimeUnit.MILLISECONDS), "its right to trade changed");
        Client reader = connect(key);
        assertEquals("TRADING_NOT_PERMITTED", reader.bid(1L));
        post(200, "keys/" + key.substring(0, key.indexOf('.')) + "/revoke", "{}");
        assertEquals(4401, reader.closed.get(AWAIT_MS, TimeUnit.MILLISECONDS));
        assertThrows(Exception.class, () -> connect(key));
        post(200, "traders/" + trader + "/trading-right", "{\"allowed\":true}");
        Client again = connect(key());
        post(200, "traders/" + trader + "/disable", "{}");
        assertEquals(4401, again.closed.get(AWAIT_MS, TimeUnit.MILLISECONDS));
    }

    /**
     * Amendment b. The first day's entries: one while it is open; two that commit after its close and before its run
     * row, dated to it, one the stage reads before the next open and one after; then one made when the close is known,
     * dated to the next day, before and after that opens. Both days clear with 0 mismatches and the wallet is exact.
     */
    @Test
    void depositsAroundTheCloseClearWithoutAMismatch() throws Exception {
        Reporter reporter = ReporterHarness.reporter(venue);
        Clearing clearing = new Clearing(TestDatabase.database()::connect, reporter, venue.pipeline()::session,
                System::nanoTime, new ClearingTiming(60_000L, 10L, 100L, 1_000L, 5_000L));
        reporter.onRunPending(clearing::wake);
        Client c = connect(key());
        assertEquals(DAY, deposit(10L));
        assertWallet(c, 10L);

        long open = VenueStatus.sessionWord(true, DAY, 0);
        roll(() -> sessions.close(DAY));
        staleWord = open;
        assertEquals(DAY, deposit(20L), "committed after the close, no run row yet");
        read();
        staleWord = null;
        assertEquals(DAY + 1, deposit(100L), "the close is known");
        roll(() -> sessions.open(DAY + 1));
        assertWallet(c, 130L);
        staleWord = open;
        assertEquals(DAY, deposit(40L));
        staleWord = null;
        assertEquals(DAY + 1, deposit(200L));
        assertWallet(c, 370L);

        clearing.start();
        reporter.start();
        try {
            await("clearing", () -> clearing.lastClearedDate() == DAY);
            read();
            assertCleared(DAY + 1, 70L);
            assertWallet(c, 370L);
            staleWord = open;   // now the run is there: V14 refuses the old date and the entry moves on
            assertEquals(DAY + 1, deposit(1L));
            staleWord = null;
            assertWallet(c, 371L);
            roll(() -> {
                sessions.close(DAY + 1);
                sessions.open(DAY + 2);
            });
            await("the second clearing", () -> clearing.lastClearedDate() == DAY + 1);
            read();
            assertCleared(DAY + 2, 371L);
            assertWallet(c, 371L);
            assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry WHERE kind = 'CLEARING'"));
        } finally {
            assertTrue(clearing.stop());
            assertTrue(reporter.stop());
        }
    }

    private static void roll(Runnable session) throws Exception {
        CompletableFuture.runAsync(session).get(AWAIT_MS, TimeUnit.MILLISECONDS);
    }

    private void read() {
        for (int i = 0; i < 2; i++) {
            long before = stage.loadedTs();
            loader.refresh();
            await("a read", () -> stage.loadedTs() > before);
            await("the stage", () -> stage.isDrained());
        }
    }

    private void assertCleared(int next, long shares) {
        assertEquals(Long.toString(shares * PX), TestDatabase.queryOne("SELECT cash FROM account_balance b JOIN account a"
                + " USING (account_id) WHERE participant_id = " + firm + " AND business_date = " + next));
        assertEquals(0, stage.clearingMismatches().count());
    }
}
