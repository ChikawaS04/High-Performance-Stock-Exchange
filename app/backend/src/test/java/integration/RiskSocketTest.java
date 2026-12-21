package integration;

import auth.AuthCounters;
import auth.AuthLimiter;
import auth.AuthService;
import auth.AuthSettings;
import auth.PasswordHasher;
import clearing.Clearing;
import clearing.ClearingTiming;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.ExchangeConfig;
import db.RequiresTestDatabase;
import db.TestDatabase;
import gateway.OrderGateway;
import http.AuthRoutes;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static integration.ReporterHarness.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Pre-trade risk as a participant meets it (P24-5): sign-in enforced, accounts in the database, orders over sockets,
 * refusals on the wire and in {@code /health}, and a day cleared by the real clearing.
 */
@RequiresTestDatabase
class RiskSocketTest {

    private static final long A = 5_001L;
    private static final long B = 5_002L;
    private static final long PX = 1_500_000L;
    /** Each firm's opening shares: a number nothing else in /health can equal by chance. */
    private static final long SHARES = 730_050L;
    private static final int DAY = JournaledVenue.BUSINESS_DATE;
    private static final long NOW = 1_797_483_600L * 1_000_000_000L;
    private static final long AWAIT_MS = 10_000L;

    @TempDir
    Path root;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<Client> clients = new ArrayList<>();

    private JournaledVenue venue;
    private OrderGateway gateway;
    private WebSocketServer server;
    private SessionController sessions;
    private AuthService service;
    private RiskStage stage;
    private RiskLoader loader;

    @BeforeEach
    void firms() {
        TestDatabase.cleanAndMigrate();
        TestDatabase.execute("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'SYSTEM', 'TEST')");
        for (long firm : new long[]{A, B}) {
            TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                            + " status, created_ts) VALUES (" + firm + ", 'Firm " + firm + "', 'EXTERNAL', 'FIRM', 'MEMBER',"
                            + " 'ACTIVE', 1)", "INSERT INTO account (participant_id) VALUES (" + firm + ")");
            TestDatabase.execute("INSERT INTO account_balance VALUES (" + account(firm) + ", " + DAY + ", " + 100L * PX + ")");
            TestDatabase.execute("INSERT INTO account_position VALUES (" + account(firm) + ", " + DAY + ", 'ASML', " + SHARES + ")");
        }
    }

    @AfterEach
    void stop() throws Exception {
        for (Client c : clients) c.ws.abort();
        if (loader != null) loader.close();
        if (server != null) server.stop();
        if (venue != null) venue.close();
    }

    private static String account(long firm) {
        return "(SELECT account_id FROM account WHERE participant_id = " + firm + ")";
    }

    private static void deposit(long firm, long cash) {
        TestDatabase.execute("INSERT INTO ledger_entry (account_id, business_date, kind, cash_delta, admin_audit_id,"
                + " created_ts) VALUES (" + account(firm) + ", " + DAY + ", 'CASH_DEPOSIT', " + cash + ", 1, 1)");
    }

    /** As Main starts it. */
    private void start(boolean enforced) throws Exception {
        Map<String, String> env = TestDatabase.venueEnvironment();
        env.put("AUTH_ENFORCED", Boolean.toString(enforced));
        ExchangeConfig config = JournaledVenue.config(root, env);
        AuthSettings settings = config.authSettings();
        service = new AuthService(settings, new PasswordHasher(64, 1, 1), () -> NOW, new AuthCounters(enforced));
        AuthRoutes routes = new AuthRoutes(service, new AuthLimiter(settings), TestDatabase.database()::connect);
        venue = JournaledVenue.create(root);
        stage = venue.riskStage(() -> PX);
        gateway = JournaledVenue.gateway(stage, () -> NOW);
        server = new WebSocketServer(0, gateway, () -> NOW, new ResendService(venue.pipeline().outboundHistory(),
                new ExecutionFrames()), venue.pipeline(), null, null, null, null, routes);
        WebSocketPublisher publisher = new WebSocketPublisher(server.getChannelGroup(), server.getBookFrameCache(),
                server.participants());
        venue.outbound().handleEventsWith(publisher.executionHandler());
        venue.snapshots().handleEventsWith(publisher.snapshotHandler());
        sessions = VenueStartup.start(venue.config(), venue.pipeline(), server, gateway, JournaledVenue.CLOCK);
        loader = RiskLoader.forVenue(config, stage, venue.pipeline().exposureHistory(), System::nanoTime);
        if (loader != null) {
            loader.start();
            await("the accounts", () -> "READY".equals(stage.state()));
        }
    }

    private final class Client implements WebSocket.Listener {
        final List<String> seen = new CopyOnWriteArrayList<>();
        final StringBuilder part = new StringBuilder();
        WebSocket ws;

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

        void limit(long id, String side, long price, long qty) throws Exception {
            ws.sendText("{\"type\":\"NEW\",\"clOrdId\":" + id + ",\"side\":\"" + side + "\",\"price\":" + price
                    + ",\"qty\":" + qty + ",\"symbol\":\"ASML\"}", true).get(AWAIT_MS, TimeUnit.MILLISECONDS);
        }

        List<String> having(String text) {
            return seen.stream().filter(f -> f.contains(text)).toList();
        }
    }

    /** A connection for {@code firm}, or a signed-out one for 0. */
    private Client connect(long firm, boolean trade) throws Exception {
        Client c = new Client();
        WebSocket.Builder b = http.newWebSocketBuilder();
        if (firm != 0L) {
            TestDatabase.execute("INSERT INTO trader (participant_id, email, display_name, role, status, created_ts)"
                    + " VALUES (" + firm + ", 't" + clients.size() + "@firm.test', 'T', 'TRADER', 'ACTIVE', 1)");
            long trader = Long.parseLong(TestDatabase.queryOne("SELECT max(trader_id) FROM trader"));
            try (Connection db = TestDatabase.database().connect()) {
                b.header("Authorization", "Bearer " + service.issueApiKey(db, firm, trader, "test", trade, true, 0L, "t").key());
            }
        }
        c.ws = b.buildAsync(URI.create("ws://127.0.0.1:" + server.boundPort() + "/ws"), c)
                .get(AWAIT_MS, TimeUnit.MILLISECONDS);
        clients.add(c);
        int open = clients.size();
        await("the channel", () -> server.getChannelGroup().size() == open);
        return c;
    }

    private JsonNode risk() {
        return health().get("risk");
    }

    private JsonNode health() {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.boundPort()
                    + "/health")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode());
            return mapper.readTree(r.body());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void aRefusalGoesToItsSenderAfterTheEchoWithItsReasonAndNoSeq() throws Exception {
        start(true);
        Client sender = connect(A, true);
        Client colleague = connect(A, true);
        Client viewer = connect(A, false);
        Client other = connect(B, true);
        sender.limit(1L, "BUY", PX, 101L);
        viewer.limit(2L, "BUY", PX, 1L);
        sender.limit(3L, "BUY", PX, 100L);
        await("the accepted order on both of the firm's connections", () -> !sender.having("ORDER_ACCEPTED").isEmpty()
                && !colleague.having("ORDER_ACCEPTED").isEmpty());
        await("the refusals", () -> !sender.having("ORDER_REJECTED").isEmpty() && !viewer.having("ORDER_REJECTED").isEmpty());

        JsonNode refused = mapper.readTree(sender.having("ORDER_REJECTED").get(0));
        assertEquals("EXEC", refused.get("type").asText());
        assertEquals(1L, refused.get("orderId").asLong());
        assertEquals("BUYING_POWER", refused.get("reason").asText());
        assertFalse(refused.has("seq"));
        assertEquals("TRADING_NOT_PERMITTED", mapper.readTree(viewer.having("ORDER_REJECTED").get(0)).get("reason").asText());
        int echo = sender.seen.indexOf(sender.having("\"FIX\"").get(0));
        assertTrue(echo >= 0 && echo < sender.seen.indexOf(sender.having("ORDER_REJECTED").get(0)), "the echo comes first");
        assertTrue(colleague.having("ORDER_REJECTED").isEmpty());
        assertTrue(other.having("ORDER_").isEmpty());
        assertEquals(2L, venue.pipeline().journaledSeq(), "the open and order 3");

        JsonNode risk = risk();
        assertEquals("READY", risk.get("state").asText());
        assertTrue(risk.get("reason").isNull());
        assertTrue(risk.get("loadedTs").asLong() > 0L);
        assertEquals(2L, risk.get("checked").asLong());
        assertEquals(1L, risk.get("refused").get("BUYING_POWER").asLong());
        assertEquals(1L, risk.get("refused").get("TRADING_NOT_PERMITTED").asLong());
        assertEquals(0L, risk.get("refused").get("PRICE_COLLAR").asLong());
        assertTrue(risk.get("queue").get("depthMax").asInt() >= 1);
        assertEquals("{\"count\":0,\"newestDate\":null}", risk.get("clearingMismatches").toString());
    }

    /** Every number in {@code node}, whatever its name, and every name under it. */
    private static void collect(JsonNode node, List<Long> numbers, List<String> names) {
        if (node.isNumber()) numbers.add(node.asLong());
        if (node.isTextual() && node.asText().matches("-?[0-9]{1,18}")) numbers.add(Long.parseLong(node.asText()));
        node.fieldNames().forEachRemaining(names::add);
        for (JsonNode child : node) collect(child, numbers, names);
    }

    private static void assertNoAccountIn(JsonNode health, long... amounts) {
        List<Long> numbers = new ArrayList<>();
        collect(health, numbers, new ArrayList<>());
        for (long secret : amounts) assertFalse(numbers.contains(secret), secret + " is in " + health);
        List<String> names = new ArrayList<>();
        collect(health.get("risk"), new ArrayList<>(), names);
        for (String name : names) {
            String n = name.toLowerCase(Locale.ROOT);
            if (name.equals(name.toUpperCase(Locale.ROOT))) continue;   // a refusal reason's counter
            assertFalse(n.contains("participant") || n.contains("cash") || n.contains("position"), name);
        }
    }

    /** As live: nothing is loaded, every order is the house's and /health says OFF. */
    @Test
    void withoutSignInNothingIsLoadedAndNothingChecked() throws Exception {
        start(false);
        assertNull(loader);
        Client c = connect(0L, true);
        c.limit(1L, "BUY", 900L * PX, 1_000_000L);
        await("the order", () -> !c.having("ORDER_ACCEPTED").isEmpty());
        JsonNode risk = risk();
        assertEquals("OFF", risk.get("state").asText());
        assertEquals(0L, risk.get("checked").asLong());
        assertTrue(risk.get("loadedTs").isNull());
    }

    /**
     * Amendment c with the real clearing. Firm A's day is fills alone; firm B also had a deposit, which clearing adds
     * to the next opening from P24-6 on (V14's roll-forward), as the stage did. Both agree, and both trade on.
     */
    @Test
    void theRealClearingIsComparedAndADepositIsNoMismatch() throws Exception {
        clearADayWithADeposit(false, b -> {
            assertEquals(List.of(DAY + 1 + " " + 111L * PX), TestDatabase.rows("SELECT business_date, cash FROM"
                    + " account_balance WHERE account_id = " + account(B) + " AND business_date = " + (DAY + 1)));
            assertEquals("{\"count\":0,\"newestDate\":null}", risk().get("clearingMismatches").toString());
            int before = b.having("ORDER_ACCEPTED").size();
            b.limit(501L, "BUY", PX, 1L);
            await("B trades on", () -> b.having("ORDER_ACCEPTED").size() > before);
        });
    }

    /**
     * {@code /health} is public: it may say that clearing differed and when, never whose account or what amounts. The
     * mismatch is made by hand: B's opening row is raised by PX after the stage loaded it, so clearing rolls forward
     * one PX more than the stage holds.
     */
    @Test
    void healthShowsAMismatchWithoutAParticipantCashOrPosition() throws Exception {
        clearADayWithADeposit(true, b -> {
            JsonNode health = health();
            assertEquals(1, health.get("risk").get("clearingMismatches").get("count").asInt());
            // both firms: cash and shares at the opening, at the close by the stage and by clearing, and after it
            assertNoAccountIn(health, A, B, 100L * PX, SHARES, 111L * PX, 112L * PX, SHARES - 4L, 96L * PX, SHARES + 4L,
                    7L * PX, SHARES + 3L, SHARES - 3L);
        });
    }

    private interface Check {
        void with(Client b) throws Exception;
    }

    /** Waits until the loader has read the database again and the stage has applied it. */
    private void reread() {
        long before = stage.loadedTs();
        loader.refresh();
        await("a read", () -> stage.loadedTs() > before);
        await("the stage", () -> stage.isDrained());
    }

    private void clearADayWithADeposit(boolean tamper, Check check) throws Exception {
        start(true);
        Reporter reporter = ReporterHarness.reporter(venue);
        Clearing clearing = new Clearing(TestDatabase.database()::connect, reporter, venue.pipeline()::session,
                System::nanoTime, new ClearingTiming(60_000L, 10L, 100L, 1_000L, 5_000L));
        reporter.onRunPending(clearing::wake);
        clearing.start();
        reporter.start();
        try {
            Client a = connect(A, true);
            Client b = connect(B, true);
            a.limit(1L, "BUY", PX, 10L);
            await("A's bid", () -> venue.pipeline().appliedSeq() == 2L);
            b.limit(1L, "SELL", PX, 4L);
            await("the trade", () -> !b.having("ORDER_FILLED").isEmpty());
            deposit(B, 7L * PX);
            loader.refresh();
            await("the deposit", () -> tries(b, 107L));
            if (tamper) {   // read once at start and never again: only clearing sees this
                TestDatabase.execute("UPDATE account_balance SET cash = cash + " + PX + " WHERE account_id = " + account(B)
                        + " AND business_date = " + DAY);
            }

            CompletableFuture.runAsync(() -> {
                sessions.close(DAY);
                sessions.open(DAY + 1);
            }).get(AWAIT_MS, TimeUnit.MILLISECONDS);
            a.limit(2L, "SELL", PX + 100L, 1L);            // a fill on the new day, before the old one is compared
            b.limit(500L, "BUY", PX + 100L, 1L);
            await("clearing", () -> clearing.lastClearedDate() == DAY);
            if (tamper) await("the comparison", () -> risk().get("clearingMismatches").get("count").asInt() > 0);
            reread();
            reread();

            check.with(b);
        } finally {
            assertTrue(clearing.stop());
            assertTrue(reporter.stop());
        }
    }

    private long probe = 1_000L;

    /** Whether {@code c} may bid for {@code shares} at PX; a bid that rests is cancelled again. */
    private boolean tries(Client c, long shares) {
        long id = probe++;
        try {
            c.limit(id, "BUY", PX, shares);
            String mine = "\"orderId\":" + id + ",";
            await("an answer", () -> c.having(mine).stream().anyMatch(f -> f.contains("ORDER_")));
            if (c.having(mine).stream().anyMatch(f -> f.contains("ORDER_REJECTED"))) return false;
            c.ws.sendText("{\"type\":\"CANCEL\",\"clOrdId\":" + probe++ + ",\"origClOrdId\":" + id + "}", true)
                    .get(AWAIT_MS, TimeUnit.MILLISECONDS);
            await("its cancel", () -> c.having(mine).stream().anyMatch(f -> f.contains("ORDER_CANCELLED")));
            return true;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
