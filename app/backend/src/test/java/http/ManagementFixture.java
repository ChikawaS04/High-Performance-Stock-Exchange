package http;

import com.lmax.disruptor.RingBuffer;
import config.ExchangeConfig;
import event.ExecutionEventFactory;
import event.OrderEventFactory;
import risk.RiskDesk;
import risk.RiskStage;
import risk.StageSync;
import auth.AuthCounters;
import auth.AuthLimiter;
import auth.AuthService;
import auth.AuthSettings;
import auth.Base32;
import auth.PasswordHasher;
import auth.Totp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.TestDatabase;
import net.WebSocketServer;
import util.VenueStatus;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The admin and firm APIs on a real server over {@code exchange_test} (P24-7a), with an enrolled admin and helpers
 * for every kind of session. Wall time is {@link #now}; the rate limiter's clock runs ahead ten seconds a check, so
 * no test meets a limit unless it stops it with {@link #freezeLimiter}.
 */
final class ManagementFixture implements AutoCloseable {

    static final long SECOND = 1_000_000_000L;
    static final String ORIGIN = "http://localhost:5173";
    static final String ADMIN_EMAIL = "ops@credo.test";
    static final String ADMIN_PASSWORD = "admin password long";
    static final String PASSWORD = "trader password long";
    static final int DAY = 20261106;          // no calendar row, so the next business date is the 7th
    static final int NEXT = 20261107;
    static final String LIMITS = "{\"maxOrderQuantity\":50,\"maxOrderNotional\":null,\"priceCollarBps\":null,"
            + "\"maxOpenOrders\":0,\"maxPosition\":null}";

    final ObjectMapper mapper = new ObjectMapper();
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    volatile long now = 1_797_483_600L * SECOND;
    volatile long session = VenueStatus.sessionWord(true, DAY, 0);
    volatile boolean freezeLimiter;
    private final AtomicLong ticks = new AtomicLong();
    volatile long monotonic;
    final AtomicLong riskReads = new AtomicLong();
    final AtomicLong connections = new AtomicLong();
    final AuthService service;
    final ManagementRoutes management;
    final WebSocketServer server;
    /** The stage the admin actions reach, on rings of its own; no loader. */
    final RiskStage stage = new RiskStage(RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024),
            RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1_024), 0L, () -> -1L, (c, t) -> stageFailure = t);
    volatile Throwable stageFailure;
    private final StageSync sync;
    long adminId;
    String adminCookie;

    ManagementFixture(boolean enforced) throws Exception {
        this(enforced, TestDatabase.database()::connect);
    }

    ManagementFixture(boolean enforced, ApiService.ConnectionSource source) throws Exception {
        TestDatabase.cleanAndMigrate();
        AuthSettings d = AuthSettings.defaults();
        AuthSettings settings = new AuthSettings(enforced, d.allowedOrigins(), d.sessionIdleNanos(), d.sessionMaxNanos(),
                d.adminIdleNanos(), d.adminMaxNanos(), d.demoIdleNanos(), d.demoMaxNanos(), 3_600, d.setupLinkTtlNanos(),
                60_000, 10_000, 60_000, 10_000, 1_000, 1_000, d.lockoutFailures(), d.lockoutNanos());
        service = new AuthService(settings, new PasswordHasher(64, 1, 1), () -> now, new AuthCounters(enforced));
        AuthLimiter limiter = new AuthLimiter(settings,
                () -> freezeLimiter ? ticks.get() : ticks.addAndGet(10L * SECOND));
        AuthRoutes routes = new AuthRoutes(service, limiter, TestDatabase.database()::connect, AuthRoutes.THREADS,
                AuthRoutes.MAX_PENDING, () -> monotonic);
        management = new ManagementRoutes(service, limiter, new AllowedOrigins(settings.allowedOrigins()), () -> {
            connections.incrementAndGet();
            return source.connect();
        }, () -> session, () -> monotonic);
        management.onRiskChanged(riskReads::incrementAndGet);
        stage.start();
        sync = StageSync.forVenue(ExchangeConfig.from(TestDatabase.venueEnvironment()), stage);
        assertTrue(sync.start());
        management.riskDesk(new RiskDesk(stage, sync, enforced, "ASML"), null);
        server = new WebSocketServer(0, null, () -> now, null, new Status(), null, null, null, null, routes, management);
        server.start();
        admin();
    }

    private static final class Status implements VenueStatus {
        @Override public boolean running() { return true; }
        @Override public long appliedSeq() { return 0; }
        @Override public long journaledSeq() { return 0; }
        @Override public long publishedSeq() { return 0; }
        @Override public long recordedSeq() { return 0; }
        @Override public long session() { return 0; }
    }

    @Override
    public void close() throws Exception {
        server.stop();
        sync.close();
        assertTrue(stage.stop(10_000L));
        assertNull(stageFailure);
    }

    interface Call<T> {
        T run(Connection c) throws SQLException;
    }

    static <T> T db(Call<T> call) {
        try (Connection c = TestDatabase.database().connect()) {
            c.setAutoCommit(false);
            return call.run(c);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private void admin() {
        AuthService.IssuedLink link = db(c -> service.bootstrapAdmin(c, ADMIN_EMAIL, "Ops Person"));
        byte[] seed = Base32.decode(db(c -> service.setup(c, link.token(), ADMIN_PASSWORD)).secret());
        db(c -> service.enrolTotp(c, link.token(), Totp.text(seed, Totp.step(now)), "test"));
        now += Totp.STEP_SECONDS * SECOND;
        adminId = Long.parseLong(TestDatabase.queryOne("SELECT admin_id FROM venue_admin"));
        AuthService.Issued<AuthService.AdminSession> s = db(c -> service.adminLogin(c, ADMIN_EMAIL, ADMIN_PASSWORD,
                Totp.text(seed, Totp.step(now)), null, "test"));
        adminCookie = AuthRoutes.ADMIN_COOKIE + "=" + s.token();
    }

    // ------------------------------------------------------------------ rows

    void firm(long id, String name) {
        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                        + " status, created_ts) VALUES (" + id + ", '" + name + "', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                "INSERT INTO account (participant_id) VALUES (" + id + ")");
    }

    /** An ACTIVE trader with a password. */
    long trader(long participantId, String email, String role) {
        TestDatabase.execute("INSERT INTO trader (participant_id, email, display_name, role, status, created_ts) VALUES ("
                + participantId + ", '" + email + "', 'Person of " + email + "', '" + role + "', 'INVITED', 1)");
        long id = Long.parseLong(TestDatabase.queryOne("SELECT max(trader_id) FROM trader"));
        String link = db(c -> service.issueSetupLink(c, id, 0L, "INVITE", adminId, 0L, "test")).token();
        assertEquals(AuthService.Setup.PASSWORD_SET, use(link, PASSWORD));
        return id;
    }

    AuthService.Setup use(String link, String password) {
        return db(c -> service.setup(c, link, password)).outcome();
    }

    long request(String kind, String email, long expires) {
        TestDatabase.execute("INSERT INTO access_request (kind, firm_name, contact_name, email, country, intended_use,"
                + " created_ts, expires_ts) VALUES ('" + kind + "', " + ("FIRM".equals(kind) ? "'Requested Firm'" : "NULL")
                + ", 'Requester Name', '" + email + "', 'Nowhere', 'testing', 1, " + expires + ")");
        return Long.parseLong(TestDatabase.queryOne("SELECT max(request_id) FROM access_request"));
    }

    /** A signed-in trader's cookie, or null when the sign-in fails. */
    String signIn(String email) {
        AuthService.Issued<AuthService.TraderSession> s = db(c -> service.login(c, email, PASSWORD, null, "test"));
        return s == null ? null : AuthRoutes.SESSION_COOKIE + "=" + s.token();
    }

    String demoCookie() {
        return AuthRoutes.SESSION_COOKIE + "=" + db(c -> service.demo(c, null, "test")).token();
    }

    boolean live(String cookie) {
        return db(c -> service.session(c, cookie.substring(cookie.indexOf('=') + 1))) != null;
    }

    // ------------------------------------------------------------------ HTTP

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.boundPort() + path))
                .timeout(Duration.ofSeconds(20));
    }

    HttpResponse<String> send(HttpRequest.Builder b) {
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    HttpResponse<String> get(String path, String cookie) {
        HttpRequest.Builder b = request(path).GET();
        if (cookie != null) b.header("Cookie", cookie);
        return send(b);
    }

    HttpResponse<String> post(String path, String body, String cookie) {
        HttpRequest.Builder b = request(path).POST(HttpRequest.BodyPublishers.ofString(body)).header("Origin", ORIGIN)
                .header("Content-Type", "application/json");
        if (cookie != null) b.header("Cookie", cookie);
        return send(b);
    }

    JsonNode json(HttpResponse<String> r) {
        try {
            return mapper.readTree(r.body());
        } catch (Exception e) {
            throw new AssertionError(r.body(), e);
        }
    }

    JsonNode ok(int status, HttpResponse<String> r) {
        assertEquals(status, r.statusCode(), r.body());
        return json(r);
    }

    static void refused(int status, String code, HttpResponse<String> r) {
        assertEquals(status + " {\"error\":\"" + code + "\"}", r.statusCode() + " " + r.body());
    }

    static void refused(int status, String code, String field, HttpResponse<String> r) {
        assertEquals(status + " {\"error\":\"" + code + "\",\"field\":\"" + field + "\"}", r.statusCode() + " " + r.body());
    }

    /** As the admin. */
    HttpResponse<String> admin(String path, String body) {
        return post("/api/admin/" + path, body, adminCookie);
    }

    JsonNode adminGet(String path) {
        return ok(200, get("/api/admin/" + path, adminCookie));
    }

    static String deposit(UUID id, long amount) {
        return "{\"requestId\":\"" + id + "\",\"kind\":\"CASH_DEPOSIT\",\"amount\":" + amount + "}";
    }

    // ------------------------------------------------------------------ the audit

    static long audits() {
        return Long.parseLong(TestDatabase.queryOne("SELECT count(*) FROM admin_audit"));
    }

    /** The newest row: action, target, outcome, reason, participant, before and after. */
    static String lastAudit() {
        return TestDatabase.queryOne("SELECT concat_ws(' ', action, target_type, target_id, outcome, reason, 'p='"
                + " || participant_id, before_state::text, '->', after_state::text) FROM admin_audit"
                + " ORDER BY audit_id DESC LIMIT 1");
    }
}
