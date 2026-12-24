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
import clearing.DemoReset;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.ExchangeConfig;
import db.TestDatabase;
import event.OrderEvent;
import gateway.OrderGateway;
import http.ApiService;
import http.AuthRoutes;
import http.ManagementRoutes;
import model.Side;
import net.ResendService;
import net.WebSocketServer;
import publisher.ExecutionFrames;
import publisher.WebSocketPublisher;
import reporter.Reporter;
import risk.RiskDesk;
import risk.RiskLoader;
import risk.RiskStage;
import risk.StageFaults;
import risk.StageSync;
import session.ConfigReferenceSource;
import session.SessionController;
import session.VenueStartup;
import util.EpochNanoClock;
import util.VenueStatus;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static integration.ReporterHarness.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The whole venue as Main wires it with a database (P24-7a-2): journal, stage, start-up halts, loader, admin API,
 * WebSockets, Reporter and clearing with the demo's reset, over {@code exchange_test}. {@link #restart} is a clean
 * stop and a new venue on the same data. The database is cleaned once, by the constructor.
 */
final class StageVenue implements AutoCloseable {

    static final long PX = 1_000_000L;
    static final int DAY = JournaledVenue.BUSINESS_DATE;
    static final String ORIGIN = "http://localhost:5173";
    private static final long AWAIT_MS = 15_000L;

    final ObjectMapper mapper = new ObjectMapper();
    final HttpClient http = HttpClient.newHttpClient();
    final Path root;
    boolean enforced;
    final AtomicInteger ids = new AtomicInteger();
    JournaledVenue venue;
    WebSocketServer server;
    OrderGateway gateway;
    SessionController sessions;
    AuthService service;
    RiskStage stage;
    StageSync sync;
    RiskLoader loader;
    Reporter reporter;
    Clearing clearing;
    ExchangeConfig config;
    Clock clock = JournaledVenue.CLOCK;
    /** What the admin API is told of the session; null for the venue's own word. */
    volatile Long staleWord;
    /** The next commit of an action is not answered: it is lost before it happens, or after. */
    volatile Lost lose;
    private String cookie;

    enum Lost { BEFORE, AFTER }

    StageVenue(Path root, boolean enforced) throws Exception {
        this.root = root;
        this.enforced = enforced;
        TestDatabase.cleanAndMigrate();
        start();
        try (Connection c = TestDatabase.database().connect()) {
            c.setAutoCommit(false);
            long now = now();
            AuthService.IssuedLink link = service.bootstrapAdmin(c, "ops@credo.test", "Ops");
            byte[] seed = Base32.decode(service.setup(c, link.token(), "admin password long").secret());
            service.enrolTotp(c, link.token(), Totp.text(seed, Totp.step(now)), "test");
            cookie = "__Host-credo_admin=" + service.adminLogin(c, "ops@credo.test", "admin password long",
                    Totp.text(seed, Totp.step(now) + 1), null, "test").token();
        }
        // The limits are not what is tested here.
        String wide = "{\"maxOrderQuantity\":100000,\"maxOrderNotional\":100000000000000,"
                + "\"priceCollarBps\":5000,\"maxOpenOrders\":10000,\"maxPosition\":10000000}";
        admin(200, "limits/default", wide);
        admin(200, "participants/2/limits", wide);   // the demo has limits of its own
        if (loader != null) refresh();
    }

    /** The clock channels' session expiries are checked by too, so sessions are of today. */
    private static long now() {
        return System.currentTimeMillis() * 1_000_000L;
    }

    void start() throws Exception {
        Map<String, String> env = TestDatabase.venueEnvironment();
        env.put("AUTH_ENFORCED", Boolean.toString(enforced));
        config = JournaledVenue.config(root, env);
        AuthSettings d = config.authSettings();
        AuthSettings settings = new AuthSettings(enforced, d.allowedOrigins(), d.sessionIdleNanos(), d.sessionMaxNanos(),
                d.adminIdleNanos(), d.adminMaxNanos(), d.demoIdleNanos(), d.demoMaxNanos(), 3_600, d.setupLinkTtlNanos(),
                60_000, 10_000, 60_000, 10_000, 1_000, 1_000, d.lockoutFailures(), d.lockoutNanos());
        service = new AuthService(settings, new PasswordHasher(64, 1, 1), StageVenue::now, new AuthCounters(enforced));
        AtomicInteger ticks = new AtomicInteger();
        ApiService.ConnectionSource source = () -> losing(TestDatabase.database().connect());
        AuthRoutes routes = new AuthRoutes(service, new AuthLimiter(settings, () -> ticks.incrementAndGet() * 10_000_000_000L),
                source);
        venue = JournaledVenue.create(config, journal.JournaledPipeline.Seams.NONE);
        EpochNanoClock epoch = new EpochNanoClock();
        stage = venue.riskStage(() -> PX);
        stage.stampCancelsWith(epoch);
        if (config.demoReset() != null) stage.resetDemo(DemoReset.PARTICIPANT_ID);
        sync = StageSync.forVenue(config, stage);
        gateway = JournaledVenue.gateway(stage, epoch);
        ManagementRoutes management = routes.management(() -> staleWord != null ? staleWord : venue.pipeline().session());
        management.riskDesk(new RiskDesk(stage, sync, enforced, config.sessionSymbol()), config.demoReset());
        server = new WebSocketServer(0, gateway, epoch, new ResendService(venue.pipeline().outboundHistory(),
                new ExecutionFrames()), venue.pipeline(), null, null, null, null, routes, management);
        WebSocketPublisher publisher = new WebSocketPublisher(server.getChannelGroup(), server.getBookFrameCache(),
                server.participants());
        venue.outbound().handleEventsWith(publisher.executionHandler());
        venue.snapshots().handleEventsWith(publisher.snapshotHandler());
        sessions = VenueStartup.start(config, venue.pipeline(), server, gateway, clock, new ConfigReferenceSource(config),
                sync);
        loader = RiskLoader.forVenue(config, stage, venue.pipeline().exposureHistory(), epoch);
        if (loader != null) {
            loader.start();
            management.onRiskChanged(loader::refresh);
            await("the accounts", () -> "READY".equals(stage.state()));
        }
        reporter = ReporterHarness.reporter(venue);
        clearing = new Clearing(TestDatabase.database()::connect, reporter, venue.pipeline()::session, epoch,
                new ClearingTiming(60_000L, 10L, 100L, 1_000L, 5_000L), config.demoReset());
        reporter.onRunPending(clearing::wake);
        clearing.onRunComplete(() -> {
            if (loader != null) loader.refresh();
        });
        clearing.start();
        reporter.start();
    }

    void stopReporter() {
        assertTrue(clearing.stop());
        assertTrue(reporter.stop());
    }

    void startReporter() {
        reporter = ReporterHarness.reporter(venue);
        reporter.start();
    }

    void stop() throws Exception {
        if (server != null) server.stop();
        if (sync != null) sync.close();
        if (loader != null) loader.close();
        if (clearing != null) clearing.stop();
        if (reporter != null) reporter.stop();
        if (venue != null) venue.close();
        server = null;
        venue = null;
    }

    void restart() throws Exception {
        stop();
        start();
    }

    @Override
    public void close() throws Exception {
        stop();
    }

    /** {@code real}, whose next commit after an audit row was written may be lost ({@link #lose}). */
    private Connection losing(Connection real) {
        boolean[] acted = new boolean[1];
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") && ((String) args[0]).startsWith("INSERT INTO admin_audit")) {
                        acted[0] = true;
                    }
                    if (method.getName().equals("commit") || method.getName().equals("rollback") && args == null) {
                        Lost how = acted[0] ? lose : null;
                        acted[0] = false;
                        if (how != null && method.getName().equals("commit")) {
                            lose = null;
                            if (how == Lost.AFTER) real.commit();
                            real.close();
                            throw new SQLException("the connection was lost", "08006");
                        }
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    // ------------------------------------------------------------------ the admin API

    HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return http.send(request.timeout(java.time.Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.boundPort() + path));
    }

    HttpResponse<String> admin(String path, String body) {
        return send(request("/api/admin/" + path).header("Origin", ORIGIN).header("Content-Type", "application/json")
                .header("Cookie", cookie).POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    JsonNode admin(int status, String path, String body) {
        HttpResponse<String> r = admin(path, body);
        assertEquals(status, r.statusCode(), r.body());
        return json(r.body());
    }

    /** An answer's status and error code. */
    String refusal(String path, String body) {
        HttpResponse<String> r = admin(path, body);
        return r.statusCode() + " " + json(r.body()).path("error").asText();
    }

    JsonNode read(String path) {
        HttpResponse<String> r = send(request(path).header("Cookie", cookie).GET());
        assertEquals(200, r.statusCode(), r.body());
        return json(r.body());
    }

    JsonNode json(String text) {
        try {
            return mapper.readTree(text);
        } catch (Exception e) {
            throw new AssertionError(text, e);
        }
    }

    /** A firm whose admin {@code email} has a password. */
    long firm(String name, String email) {
        JsonNode p = admin(201, "participants", "{\"name\":\"" + name + "\",\"kind\":\"FIRM\",\"trader\":{\"displayName\":\"T\","
                + "\"email\":\"" + email + "\",\"role\":\"FIRM_ADMIN\"}}");
        password(p.path("trader"));
        return p.path("participantId").asLong();
    }

    long trader(long firm, String email, String role) {
        JsonNode t = admin(201, "participants/" + firm + "/traders", "{\"displayName\":\"T\",\"email\":\"" + email
                + "\",\"role\":\"" + role + "\"}");
        password(t);
        return t.path("traderId").asLong();
    }

    private void password(JsonNode trader) {
        try (Connection c = TestDatabase.database().connect()) {
            c.setAutoCommit(false);
            assertEquals(AuthService.Setup.PASSWORD_SET,
                    service.setup(c, trader.path("setupLink").path("token").asText(), "trader password long").outcome());
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    static String money(String kind, UUID id, long amount) {
        return "{\"requestId\":\"" + id + "\",\"kind\":\"" + kind + "\",\"amount\":" + amount + "}";
    }

    static String shares(String kind, UUID id, long quantity) {
        return "{\"requestId\":\"" + id + "\",\"kind\":\"" + kind + "\",\"symbol\":\"ASML\",\"quantity\":" + quantity + "}";
    }

    void deposit(long firm, long cash, long quantity) {
        if (cash > 0L) admin(201, ledger(firm), money("CASH_DEPOSIT", UUID.randomUUID(), cash));
        if (quantity > 0L) admin(201, ledger(firm), shares("SECURITIES_DEPOSIT", UUID.randomUUID(), quantity));
        if (loader != null) refresh();
    }

    static String ledger(long firm) {
        return "participants/" + firm + "/ledger";
    }

    /** The loader has read again and the stage has applied it. */
    void refresh() {
        for (int i = 0; i < 2; i++) {
            long before = stage.loadedTs();
            loader.refresh();
            await("a read", () -> stage.loadedTs() > before);
            await("the stage", stage::isDrained);
        }
    }

    JsonNode live(long participant) {
        return read("/api/admin/participants/" + participant).path("live");
    }

    // ------------------------------------------------------------------ the session

    void close(int date) throws Exception {
        CompletableFuture.runAsync(() -> sessions.close(date)).get(AWAIT_MS, TimeUnit.MILLISECONDS);
    }

    void open(int date) throws Exception {
        CompletableFuture.runAsync(() -> sessions.open(date)).get(AWAIT_MS, TimeUnit.MILLISECONDS);
    }

    void awaitCleared(int date) {
        await("clearing of " + date + " (" + clearing.lastClearedDate() + ")", () -> clearing.lastClearedDate() == date);
        if (loader != null) refresh();
    }

    long session() {
        return VenueStatus.sessionDate(venue.pipeline().session());
    }

    void caughtUp() {
        applied();
        await("the Reporter", () -> reporter.outboundSeq() >= venue.pipeline().publishedSeq());
    }

    /** Everything sent has been matched and the stage has seen the results; the database may lag. */
    void stageCaughtUp() {
        applied();
        await("the recorder", () -> venue.pipeline().recordedSeq() == venue.pipeline().publishedSeq());
    }

    /**
     * Applied is compared with what the stage forwarded, not with what is journaled: a command still in the inbound ring
     * is in neither of those two.
     */
    private void applied() {
        await("the engine", () -> stage.isDrained()
                && venue.pipeline().appliedSeq() >= StageFaults.forwardedSeq(stage));
        await("the stage", () -> StageFaults.sawEveryEvent(stage));
    }

    /** A house order, on the gateway's own thread. */
    void house(byte[] fix) {
        try {
            server.gatewayExecutor().submit(() -> gateway.onFrame(fix, OrderGateway.HOUSE_PARTICIPANT_ID,
                    OrderEvent.NO_TRADER, null)).get(AWAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Every resting order as participant, side, price and open quantity, in the engine's order. Only after
     * {@link #caughtUp} or {@link #stageCaughtUp}: it reads the engine's own book.
     */
    List<String> book() {
        List<String> out = new CopyOnWriteArrayList<>();
        venue.engine().visitResting((order, pegged) -> out.add(order.getParticipantID() + "/" + order.getOrderID() + " "
                + order.getSide() + " " + order.getPrice() + " " + order.getQuantity() + (pegged ? " peg" : "")));
        return out;
    }

    // ------------------------------------------------------------------ clients

    Client key(long firm, long trader) {
        String key = admin(201, "participants/" + firm + "/keys", "{\"traderId\":" + trader
                + ",\"label\":\"k\",\"trade\":true,\"read\":true}").path("key").asText();
        return connect("Authorization", "Bearer " + key);
    }

    Client session(String email) {
        try (Connection c = TestDatabase.database().connect()) {
            c.setAutoCommit(false);
            AuthService.Issued<AuthService.TraderSession> s = service.login(c, email, "trader password long", null, "test");
            assertNotNull(s, "no sign-in for " + email);
            return connect("Cookie", "__Host-credo_session=" + s.token());
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /** A new demo session's client, or null when the venue gives none. */
    Client demo() {
        try (Connection c = TestDatabase.database().connect()) {
            c.setAutoCommit(false);
            AuthService.Issued<AuthService.TraderSession> s = service.demo(c, null, "test");
            return s == null ? null : connect("Cookie", "__Host-credo_session=" + s.token());
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    Client connect(String header, String value) {
        Client c = new Client();
        try {
            c.ws = http.newWebSocketBuilder().header(header, value).header("Origin", ORIGIN)
                    .buildAsync(URI.create("ws://127.0.0.1:" + server.boundPort() + "/ws"), c)
                    .get(AWAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return c;
    }

    /** One WebSocket and what its owner makes of the frames: its own cash and position from its own fills. */
    final class Client implements WebSocket.Listener {
        final List<JsonNode> seen = new CopyOnWriteArrayList<>();
        final StringBuilder part = new StringBuilder();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final Map<Long, Boolean> buys = new ConcurrentHashMap<>();
        WebSocket ws;
        volatile long cash;
        volatile long position;

        @Override
        public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                JsonNode f = json(part.toString());
                part.setLength(0);
                if (!"BOOK".equals(f.path("type").asText())) seen.add(f);
                if (f.path("execType").asText().endsWith("FILLED")) {
                    tally(f, f.path("aggressorOrderId").asLong());
                    tally(f, f.path("passiveOrderId").asLong());
                }
            }
            w.request(1);
            return null;
        }

        private void tally(JsonNode f, long id) {
            Boolean buy = buys.get(id);
            if (buy == null) return;
            long q = f.path("filledQuantity").asLong();
            position += buy ? q : -q;
            cash += (buy ? -q : q) * f.path("price").asLong();
        }

        @Override
        public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
            closed.complete(code);
            return null;
        }

        void send(String frame) {
            try {
                ws.sendText(frame, true).get(AWAIT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        /** Sends a NEW and returns its id. {@code more} is further JSON fields, each with a leading comma. */
        long order(Side side, long price, long quantity, String more) {
            long id = ids.incrementAndGet();
            buys.put(id, side == Side.BUY);
            send("{\"type\":\"NEW\",\"clOrdId\":" + id + ",\"side\":\"" + side + "\"" + (price > 0L ? ",\"price\":" + price : "")
                    + ",\"qty\":" + quantity + ",\"symbol\":\"ASML\"" + more + "}");
            return id;
        }

        long order(Side side, long price, long quantity) {
            return order(side, price, quantity, "");
        }

        /** The execTypes of an order so far, a refusal with its reason. */
        List<String> events(long id) {
            return seen.stream().filter(f -> "EXEC".equals(f.path("type").asText()) && f.path("orderId").asLong() == id)
                    .map(f -> f.path("execType").asText() + (f.has("reason") ? " " + f.path("reason").asText() : "")).toList();
        }

        /** How much of an order has traded, as either side: a resting one learns it from the aggressor's event. */
        long filled(long id) {
            return seen.stream().filter(f -> f.path("execType").asText().endsWith("FILLED")
                    && (f.path("aggressorOrderId").asLong() == id || f.path("passiveOrderId").asLong() == id))
                    .mapToLong(f -> f.path("filledQuantity").asLong()).sum();
        }

        String first(long id) {
            await("an answer for order " + id, () -> !events(id).isEmpty());
            return events(id).get(0);
        }

        /** Sends an order that must rest. */
        long rest(Side side, long price, long quantity, String more) {
            long id = order(side, price, quantity, more);
            assertEquals("ORDER_ACCEPTED", first(id));
            return id;
        }

        int awaitClosed() {
            try {
                return closed.get(AWAIT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }
}
