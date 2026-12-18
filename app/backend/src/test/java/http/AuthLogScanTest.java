package http;

import auth.AuthCounters;
import auth.AuthLimiter;
import auth.AuthService;
import auth.AuthSettings;
import auth.Base32;
import auth.PasswordHasher;
import auth.Tokens;
import auth.Totp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.RequiresTestDatabase;
import db.TestDatabase;
import net.WebSocketServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D17: no secret reaches a log. Every flow runs over HTTP, and the admin library calls directly, with
 * {@code System.err} captured (slf4j-simple writes there and looks the stream up on every write). No password,
 * session token, setup token, TOTP seed or API key secret may appear in any line, in any encoding we hold.
 */
@RequiresTestDatabase
class AuthLogScanTest {

    private static final String ORIGIN = "http://localhost:5173";
    private static final long SECOND = 1_000_000_000L;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> secrets = new ArrayList<>();
    private int port;
    private long now = 1_797_483_600L * SECOND;

    private HttpResponse<String> post(String path, String body, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("Origin", ORIGIN).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (cookie != null) b.header("Cookie", cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String cookie(HttpResponse<String> r) {
        String c = r.headers().allValues("set-cookie").get(0);
        String token = c.substring(c.indexOf('=') + 1, c.indexOf(';'));
        secrets.add(token);
        return c.substring(0, c.indexOf(';'));
    }

    @Test
    void noSecretAppearsInAnyLogLine() throws Exception {
        TestDatabase.cleanAndMigrate();
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream tee = new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                captured.write(b);
                original.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                captured.write(b, off, len);
                original.write(b, off, len);
            }
        }, true, StandardCharsets.UTF_8);
        System.setErr(tee);
        WebSocketServer server = null;
        try {
            // Limits high enough that every flow below reaches the database (the limits are AuthRoutesTest's).
            AuthSettings d = AuthSettings.defaults();
            AuthSettings settings = new AuthSettings(false, d.allowedOrigins(), d.sessionIdleNanos(), d.sessionMaxNanos(),
                    d.adminIdleNanos(), d.adminMaxNanos(), d.demoIdleNanos(), d.demoMaxNanos(), 3_600,
                    d.setupLinkTtlNanos(), 60_000, 10_000, 60_000, 10_000, 1_000, 1_000, d.lockoutFailures(),
                    d.lockoutNanos());
            AuthService service = new AuthService(settings, new PasswordHasher(64, 1, 1), () -> now, new AuthCounters(false));
            server = new WebSocketServer(0, null, System::nanoTime, null, null, null, null, null, null,
                    new AuthRoutes(service, new AuthLimiter(settings), TestDatabase.database()::connect,
                            AuthRoutes.THREADS, AuthRoutes.MAX_PENDING, System::nanoTime));
            server.start();
            port = server.boundPort();
            runEveryFlow(service, settings);
        } finally {
            if (server != null) server.stop();
            System.setErr(original);
        }
        String log = captured.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("signed in"), "the capture saw the venue's log lines:\n" + log);
        assertTrue(secrets.size() >= 12, "secrets gathered: " + secrets.size());
        for (String s : secrets) {
            assertFalse(log.contains(s), "a secret reached the log");
        }
    }

    private void runEveryFlow(AuthService service, AuthSettings settings) throws Exception {
        String adminPassword = "admin log scan password";
        String traderPassword = "trader log scan password";
        secrets.add(adminPassword);
        secrets.add(traderPassword);
        secrets.add("wrong log scan password");

        AuthService.IssuedLink adminLink;
        try (Connection c = TestDatabase.database().connect()) {
            adminLink = service.bootstrapAdmin(c, "ops@credo.test", "Ops");
        }
        secrets.add(adminLink.token());
        JsonNode first = mapper.readTree(post("/auth/setup", "{\"token\":\"" + adminLink.token() + "\",\"password\":\""
                + adminPassword + "\"}", null).body());
        byte[] seed = Base32.decode(first.path("secret").asText());
        secrets.add(first.path("secret").asText());
        secrets.add(HexFormat.of().formatHex(seed));
        post("/auth/setup", "{\"token\":\"" + adminLink.token() + "\",\"password\":\"" + adminPassword + "x\"}", null);
        post("/auth/admin/totp", "{\"token\":\"" + adminLink.token() + "\",\"code\":\"000000\"}", null);
        post("/auth/admin/totp", "{\"token\":\"" + adminLink.token() + "\",\"code\":\"" + Totp.text(seed, Totp.step(now)) + "\"}", null);
        now += 30 * SECOND;
        String adminCookie = cookie(post("/auth/admin/login", "{\"email\":\"ops@credo.test\",\"password\":\"" + adminPassword
                + "\",\"code\":\"" + Totp.text(seed, Totp.step(now)) + "\"}", null));
        for (int i = 0; i < settings.lockoutFailures(); i++) {
            post("/auth/admin/login", "{\"email\":\"ops@credo.test\",\"password\":\"wrong log scan password\",\"code\":\"123456\"}", null);
        }
        get("/auth/admin/session", adminCookie);
        post("/auth/admin/logout", "{}", adminCookie);

        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                        + " status, created_ts) VALUES (1001, 'Firm A', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                "INSERT INTO account (participant_id) VALUES (1001)",
                "INSERT INTO trader (participant_id, email, display_name, role, status, created_ts)"
                        + " VALUES (1001, 'alice@firm.test', 'Alice', 'TRADER', 'INVITED', 1)");
        long traderId = Long.parseLong(TestDatabase.queryOne("SELECT trader_id FROM trader WHERE email = 'alice@firm.test'"));
        long adminId = Long.parseLong(TestDatabase.queryOne("SELECT admin_id FROM venue_admin"));
        String link;
        AuthService.IssuedApiKey key;
        try (Connection c = TestDatabase.database().connect()) {
            link = service.issueSetupLink(c, traderId, 0L, "INVITE", adminId, 0L, "scan").token();
            key = service.issueApiKey(c, 1001, traderId, "scan", true, true, adminId, "scan");
        }
        secrets.add(link);
        secrets.add(key.key().substring(key.key().indexOf('.') + 1));
        post("/auth/setup", "{\"token\":\"" + link + "\",\"password\":\"" + traderPassword + "\"}", null);
        for (int i = 0; i < 3; i++) {
            post("/auth/login", "{\"email\":\"alice@firm.test\",\"password\":\"wrong log scan password\"}", null);
        }
        String traderCookie = cookie(post("/auth/login", "{\"email\":\"alice@firm.test\",\"password\":\"" + traderPassword + "\"}", null));
        get("/auth/session", traderCookie);
        post("/auth/logout", "", traderCookie);
        String demoCookie = cookie(post("/auth/demo", "", null));
        cookie(post("/auth/demo", "", demoCookie));
        try (Connection c = TestDatabase.database().connect()) {
            assertNotNull(service.authenticateApiKey(c, key.key()));
            service.authenticateApiKey(c, key.keyId() + "." + Tokens.newToken());
            service.revokeApiKey(c, key.keyId(), adminId, 0L, "scan");
            service.revokeTraderSessions(c, traderId, adminId, 0L, "scan");
            service.revokeParticipantSessions(c, 1001, adminId, "scan");
            String reset = service.issueSetupLink(c, traderId, 0L, "RESET", adminId, 0L, "scan").token();
            secrets.add(reset);
            service.setup(c, reset, traderPassword + " two");
            secrets.add(traderPassword + " two");
            now += 13 * 3600 * SECOND;
            service.sweep(c);
        }
    }
}
