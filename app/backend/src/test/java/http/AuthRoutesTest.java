package http;

import auth.AuthCounters;
import auth.AuthLimiter;
import auth.AuthService;
import auth.AuthSettings;
import auth.Base32;
import auth.PasswordHasher;
import auth.Totp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.RequiresTestDatabase;
import db.TestDatabase;
import net.WebSocketServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The {@code /auth} routes over real sockets on the server's one port, against {@code exchange_test} (P24-2): every
 * route and status, the cookie attributes, the CSRF checks, the limits, BUSY, and the database being down.
 */
@RequiresTestDatabase
class AuthRoutesTest {

    private static final long AWAIT_S = 20L;
    private static final String ORIGIN = "http://localhost:5173";
    private static final long SECOND = 1_000_000_000L;
    private static final String PASSWORD = "trader password long";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(AWAIT_S)).build();
    private final ObjectMapper mapper = new ObjectMapper();
    private WebSocketServer server;
    private int port;
    private long now = 1_797_483_600L * SECOND;
    private AuthCounters counters;
    private AuthService service;

    @BeforeEach
    void database() {
        TestDatabase.cleanAndMigrate();
    }

    @AfterEach
    void stop() throws InterruptedException {
        if (server != null) server.stop();
    }

    private void start(int maxPending, ApiService.ConnectionSource connections) throws InterruptedException {
        AuthSettings settings = AuthSettings.defaults();
        counters = new AuthCounters(false);
        service = new AuthService(settings, new PasswordHasher(64, 1, 1), () -> now, counters);
        AuthRoutes routes = new AuthRoutes(service, new AuthLimiter(settings), connections, AuthRoutes.THREADS,
                maxPending, System::nanoTime);
        server = new WebSocketServer(0, null, System::nanoTime, null, null, null, null, null, null, routes);
        server.start();
        port = server.boundPort();
    }

    private void start() throws InterruptedException {
        start(AuthRoutes.MAX_PENDING, TestDatabase.database()::connect);
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(AWAIT_S)).GET();
        if (cookie != null) b.header("Cookie", cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String origin, String contentType, String cookie)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(AWAIT_S)).POST(HttpRequest.BodyPublishers.ofString(body));
        if (origin != null) b.header("Origin", origin);
        if (contentType != null) b.header("Content-Type", contentType);
        if (cookie != null) b.header("Cookie", cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return post(path, body, ORIGIN, "application/json", null);
    }

    private static String cookieValue(HttpResponse<String> r, String name) {
        for (String c : r.headers().allValues("set-cookie")) {
            if (c.startsWith(name + "=")) return c.substring(name.length() + 1, c.indexOf(';'));
        }
        return null;
    }

    private static void assertCommon(HttpResponse<String> r) {
        assertEquals("no-store", r.headers().firstValue("cache-control").orElse(null));
    }

    private <T> T db(SqlCall<T> call) {
        try (Connection c = TestDatabase.database().connect()) {
            return call.run(c);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private interface SqlCall<T> {
        T run(Connection c) throws SQLException;
    }

    // ------------------------------------------------------------------ routes, methods and checks

    @Test
    void noSessionIs401AndTheCookieIsNotTouched() throws Exception {
        start();
        HttpResponse<String> r = get("/auth/session", null);
        assertEquals(401, r.statusCode());
        assertEquals("{\"error\":\"UNAUTHENTICATED\"}", r.body());
        assertEquals("application/json", r.headers().firstValue("content-type").orElse(null));
        assertTrue(r.headers().allValues("set-cookie").isEmpty());
        assertCommon(r);
        HttpResponse<String> stale = get("/auth/session", "__Host-credo_session=" + auth.Tokens.newToken());
        assertEquals(401, stale.statusCode());
        assertEquals(List.of("__Host-credo_session=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict"),
                stale.headers().allValues("set-cookie"));
    }

    @Test
    void aDemoSessionCarriesAHostOnlyStrictSecureHttpOnlyCookie() throws Exception {
        start();
        HttpResponse<String> r = post("/auth/demo", "");
        assertEquals(200, r.statusCode(), r.body());
        List<String> cookies = r.headers().allValues("set-cookie");
        assertEquals(1, cookies.size());
        String c = cookies.get(0);
        assertTrue(c.matches("__Host-credo_session=[A-Za-z0-9_-]{43}; Path=/; Max-Age=7200; Secure; HttpOnly; SameSite=Strict"), c);
        assertFalse(c.toLowerCase().contains("domain"));
        assertCommon(r);
        JsonNode body = mapper.readTree(r.body());
        assertEquals("DEMO", body.path("kind").asText());
        assertEquals("CREDO Demo", body.path("participant").path("name").asText());

        HttpResponse<String> session = get("/auth/session", "a=b; __Host-credo_session=" + cookieValue(r, "__Host-credo_session"));
        assertEquals(200, session.statusCode());
        assertEquals(body, mapper.readTree(session.body()));
        assertEquals(2, mapper.readTree(session.body()).path("participant").path("id").asLong());
    }

    @Test
    void aPostWithoutAnAllowedOriginOrJsonIsForbidden() throws Exception {
        start();
        assertEquals(403, post("/auth/demo", "", null, "application/json", null).statusCode());
        assertEquals(403, post("/auth/demo", "", "https://evil.example", "application/json", null).statusCode());
        assertEquals(403, post("/auth/demo", "", "http://localhost:5173/", "application/json", null).statusCode());
        assertEquals(403, post("/auth/demo", "", "null", "application/json", null).statusCode());
        assertEquals(403, post("/auth/demo", "", ORIGIN, null, null).statusCode());
        assertEquals(403, post("/auth/demo", "", ORIGIN, "text/plain", null).statusCode());
        assertEquals(403, post("/auth/demo", "", ORIGIN, "application/x-www-form-urlencoded", null).statusCode());
        HttpResponse<String> r = post("/auth/login", "{\"email\":\"a@b.c\",\"password\":\"x\"}", null, "application/json", null);
        assertEquals(403, r.statusCode());
        assertEquals("{\"error\":\"FORBIDDEN\"}", r.body());
        assertCommon(r);
        assertEquals(200, post("/auth/demo", "", "HTTP://LOCALHOST:5173", "Application/JSON; charset=utf-8", null).statusCode());
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) - 1 FROM auth_session"));
    }

    @Test
    void wrongMethodsAre405WithAllowUnknownPaths404AndBigBodies413() throws Exception {
        start();
        HttpResponse<String> getLogin = get("/auth/login", null);
        assertEquals(405, getLogin.statusCode());
        assertEquals("POST", getLogin.headers().firstValue("allow").orElse(null));
        assertCommon(getLogin);
        HttpResponse<String> postSession = post("/auth/session", "{}");
        assertEquals(405, postSession.statusCode());
        assertEquals("GET", postSession.headers().firstValue("allow").orElse(null));
        assertEquals(404, get("/auth", null).statusCode());
        assertEquals(404, get("/auth/", null).statusCode());
        assertEquals(404, post("/auth/admin", "{}").statusCode());
        assertEquals(404, get("/auth/session/x", null).statusCode());
        assertEquals(413, post("/auth/login", "{\"email\":\"" + "a".repeat(5_000) + "\"}").statusCode());
        assertEquals(200, post("/auth/demo", " ".repeat(4_094) + "{}").statusCode(), "4 KiB exactly is accepted");
    }

    @Test
    void malformedBodiesAre400() throws Exception {
        start();
        assertEquals(400, post("/auth/login", "not json").statusCode());
        assertEquals(400, post("/auth/login", "[]").statusCode());
        assertEquals(400, post("/auth/login", "{\"email\":\"a@b.c\"}").statusCode());
        assertEquals(400, post("/auth/login", "{\"email\":\"a@b.c\",\"password\":7}").statusCode());
        assertEquals(400, post("/auth/setup", "{\"token\":\"x\"}").statusCode());
        assertEquals(400, post("/auth/admin/login", "{\"email\":\"a@b.c\",\"password\":\"p\"}").statusCode());
    }

    // ------------------------------------------------------------------ the trader flow

    @Test
    void setupThenSignInThenSignOut() throws Exception {
        start();
        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                + " status, created_ts) VALUES (1001, 'Firm A', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                "INSERT INTO account (participant_id) VALUES (1001)",
                "INSERT INTO trader (participant_id, email, display_name, role, status, created_ts)"
                        + " VALUES (1001, 'alice@firm.test', 'Alice', 'TRADER', 'INVITED', 1)");
        long traderId = Long.parseLong(TestDatabase.queryOne("SELECT trader_id FROM trader WHERE email = 'alice@firm.test'"));
        AuthService.IssuedLink admin = db(c -> service.bootstrapAdmin(c, "ops@credo.test", "Ops"));
        long adminId = Long.parseLong(TestDatabase.queryOne("SELECT admin_id FROM venue_admin"));
        String link = db(c -> service.issueSetupLink(c, traderId, 0L, "INVITE", adminId, 0L, "t")).token();
        assertNotNull(admin);

        HttpResponse<String> weak = post("/auth/setup", "{\"token\":\"" + link + "\",\"password\":\"short\"}");
        assertEquals(400, weak.statusCode());
        assertEquals("{\"error\":\"WEAK_PASSWORD\"}", weak.body());
        HttpResponse<String> set = post("/auth/setup", "{\"token\":\"" + link + "\",\"password\":\"" + PASSWORD + "\"}");
        assertEquals(200, set.statusCode());
        assertEquals("{\"result\":\"PASSWORD_SET\"}", set.body());
        assertTrue(set.headers().allValues("set-cookie").isEmpty(), "setup does not sign in");
        assertEquals("{\"error\":\"INVALID_LINK\"}",
                post("/auth/setup", "{\"token\":\"" + link + "\",\"password\":\"" + PASSWORD + "\"}").body());

        HttpResponse<String> wrong = post("/auth/login", "{\"email\":\"alice@firm.test\",\"password\":\"wrong password\"}");
        assertEquals(401, wrong.statusCode());
        assertEquals("{\"error\":\"INVALID_CREDENTIALS\"}", wrong.body());
        HttpResponse<String> unknown = post("/auth/login", "{\"email\":\"bob@firm.test\",\"password\":\"wrong password\"}");
        assertEquals(wrong.body(), unknown.body());

        HttpResponse<String> in = post("/auth/login", "{\"email\":\"Alice@Firm.test\",\"password\":\"" + PASSWORD + "\"}");
        assertEquals(200, in.statusCode());
        String token = cookieValue(in, "__Host-credo_session");
        assertTrue(in.headers().allValues("set-cookie").get(0).contains("Max-Age=43200"));
        JsonNode body = mapper.readTree(in.body());
        assertEquals("TRADER", body.path("kind").asText());
        assertEquals("Alice", body.path("trader").path("displayName").asText());
        assertEquals(1001, body.path("participant").path("id").asLong());

        HttpResponse<String> out = post("/auth/logout", "", ORIGIN, "application/json", "__Host-credo_session=" + token);
        assertEquals(204, out.statusCode());
        assertEquals("", out.body());
        assertEquals(List.of("__Host-credo_session=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict"),
                out.headers().allValues("set-cookie"));
        assertEquals(401, get("/auth/session", "__Host-credo_session=" + token).statusCode());
        assertEquals(1L, counters.signInsSucceeded());
        assertEquals(2L, counters.signInsFailed());
    }

    @Test
    void aSignInDeletesTheSessionItsCookieNamed() throws Exception {
        start();
        String first = cookieValue(post("/auth/demo", ""), "__Host-credo_session");
        HttpResponse<String> second = post("/auth/demo", "", ORIGIN, "application/json", "__Host-credo_session=" + first);
        String token = cookieValue(second, "__Host-credo_session");
        assertNotEquals(first, token);
        assertEquals(401, get("/auth/session", "__Host-credo_session=" + first).statusCode());
        assertEquals(200, get("/auth/session", "__Host-credo_session=" + token).statusCode());
    }

    // ------------------------------------------------------------------ the admin flow

    @Test
    void adminEnrolmentAndSignInOverHttp() throws Exception {
        start();
        String link = db(c -> service.bootstrapAdmin(c, "ops@credo.test", "Ops")).token();
        HttpResponse<String> first = post("/auth/setup", "{\"token\":\"" + link + "\",\"password\":\"admin password long\"}");
        assertEquals(200, first.statusCode());
        JsonNode r = mapper.readTree(first.body());
        assertEquals("TOTP_REQUIRED", r.path("result").asText());
        byte[] seed = Base32.decode(r.path("secret").asText());
        assertTrue(r.path("otpauthUri").asText().startsWith("otpauth://totp/"));
        assertEquals("{\"error\":\"INVALID_LINK\"}",
                post("/auth/setup", "{\"token\":\"" + link + "\",\"password\":\"another password long\"}").body());
        assertEquals("{\"error\":\"INVALID_CODE\"}",
                post("/auth/admin/totp", "{\"token\":\"" + link + "\",\"code\":\"" + Totp.text(seed, Totp.step(now) + 4) + "\"}").body());
        assertEquals("{\"result\":\"ENROLLED\"}",
                post("/auth/admin/totp", "{\"token\":\"" + link + "\",\"code\":\"" + Totp.text(seed, Totp.step(now)) + "\"}").body());

        now += 30 * SECOND;
        String code = Totp.text(seed, Totp.step(now));
        HttpResponse<String> in = post("/auth/admin/login",
                "{\"email\":\"ops@credo.test\",\"password\":\"admin password long\",\"code\":\"" + code + "\"}");
        assertEquals(200, in.statusCode(), in.body());
        assertTrue(in.headers().allValues("set-cookie").get(0)
                .matches("__Host-credo_admin=[A-Za-z0-9_-]{43}; Path=/; Max-Age=14400; Secure; HttpOnly; SameSite=Strict"));
        String token = cookieValue(in, "__Host-credo_admin");
        HttpResponse<String> replay = post("/auth/admin/login",
                "{\"email\":\"ops@credo.test\",\"password\":\"admin password long\",\"code\":\"" + code + "\"}");
        assertEquals(401, replay.statusCode());

        HttpResponse<String> session = get("/auth/admin/session", "__Host-credo_admin=" + token);
        assertEquals(200, session.statusCode());
        assertEquals("ops@credo.test", mapper.readTree(session.body()).path("admin").path("email").asText());
        assertEquals(401, get("/auth/session", "__Host-credo_session=" + token).statusCode(), "cookies are not interchangeable");
        assertEquals(401, get("/auth/admin/session", "__Host-credo_session=" + token).statusCode());

        HttpResponse<String> out = post("/auth/admin/logout", "{}", ORIGIN, "application/json", "__Host-credo_admin=" + token);
        assertEquals(204, out.statusCode());
        assertEquals(List.of("__Host-credo_admin=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict"),
                out.headers().allValues("set-cookie"));
        assertEquals(401, get("/auth/admin/session", "__Host-credo_admin=" + token).statusCode());
    }

    // ------------------------------------------------------------------ limits and failures

    @Test
    void theSeventhDemoInAnHourFromOneAddressIs429() throws Exception {
        start();
        for (int i = 0; i < 6; i++) assertEquals(200, post("/auth/demo", "").statusCode(), "demo " + i);
        HttpResponse<String> r = post("/auth/demo", "");
        assertEquals(429, r.statusCode());
        assertEquals("{\"error\":\"RATE_LIMITED\"}", r.body());
        assertEquals("600", r.headers().firstValue("retry-after").orElse(null));
        assertCommon(r);
        assertEquals(1L, counters.rateLimited());
    }

    @Test
    void theEleventhCredentialCheckFromOneAddressIs429BeforeAnyDatabaseWork() throws Exception {
        start();
        for (int i = 0; i < 5; i++) {
            assertEquals(401, post("/auth/login", "{\"email\":\"x" + i + "@firm.test\",\"password\":\"wrong one\"}").statusCode());
        }
        for (int i = 0; i < 5; i++) {
            assertEquals(400, post("/auth/setup", "{\"token\":\"" + auth.Tokens.newToken() + "\",\"password\":\"long enough pw\"}").statusCode());
        }
        HttpResponse<String> r = post("/auth/login", "{\"email\":\"y@firm.test\",\"password\":\"wrong one\"}");
        assertEquals(429, r.statusCode());
        assertEquals("12", r.headers().firstValue("retry-after").orElse(null));
        assertEquals(200, post("/auth/demo", "").statusCode(), "the demo has its own bucket");
    }

    @Test
    void aFullExecutorIs503Busy() throws Exception {
        start(0, TestDatabase.database()::connect);
        HttpResponse<String> r = get("/auth/session", null);
        assertEquals(503, r.statusCode());
        assertEquals("{\"error\":\"BUSY\"}", r.body());
        assertEquals("1", r.headers().firstValue("retry-after").orElse(null));
        assertCommon(r);
        assertEquals(1L, counters.busy());
    }

    @Test
    void aDatabaseThatIsDownIs503() throws Exception {
        start(AuthRoutes.MAX_PENDING, () -> {
            throw new SQLException("down", "08001");
        });
        HttpResponse<String> r = post("/auth/demo", "");
        assertEquals(503, r.statusCode());
        assertEquals("{\"error\":\"DATABASE_UNAVAILABLE\"}", r.body());
        assertEquals("5", r.headers().firstValue("retry-after").orElse(null));
    }

    @Test
    void withoutAHandlerEveryAuthPathIs404() throws Exception {
        server = new WebSocketServer(0, null, System::nanoTime, null, null, null, null, null, null, null);
        server.start();
        port = server.boundPort();
        assertEquals(404, get("/auth/session", null).statusCode());
        assertEquals(404, post("/auth/demo", "").statusCode());
    }

    @Test
    void pipelinedRequestsAreAnsweredInOrder() throws Exception {
        start();
        String token = cookieValue(post("/auth/demo", ""), "__Host-credo_session");
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
            s.setSoTimeout((int) (AWAIT_S * 1000));
            String req = "GET /auth/session HTTP/1.1\r\nHost: x\r\nCookie: __Host-credo_session=" + token + "\r\n\r\n"
                    + "GET /auth/nope HTTP/1.1\r\nHost: x\r\n\r\n"
                    + "GET /auth/session HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n";
            s.getOutputStream().write(req.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String all = new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
            int a = all.indexOf("HTTP/1.1 200");
            int b = all.indexOf("HTTP/1.1 404");
            int c = all.indexOf("HTTP/1.1 401");
            assertTrue(a >= 0 && a < b && b < c, all);
        }
    }
}
