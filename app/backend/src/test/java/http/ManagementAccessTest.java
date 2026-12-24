package http;

import auth.AuthService;
import com.fasterxml.jackson.databind.JsonNode;
import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static http.ManagementFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Who reaches the admin and firm routes and how (P24-7a). The access test walks {@link ManagementRoutes#ROUTES}, so a
 * route added later is covered without touching it.
 */
@RequiresTestDatabase
class ManagementAccessTest {

    private ManagementFixture f;

    @AfterEach
    void stop() throws Exception {
        if (f != null) f.close();
    }

    private static String concrete(ManagementRoutes.Route r) {
        return r.full().replace("#", "1001").replace("$", "ck_00000000000000000000");
    }

    private HttpResponse<String> call(ManagementRoutes.Route r, String... headers) {
        HttpRequest.Builder b = f.request(concrete(r));
        if ("GET".equals(r.method())) {
            b.GET();
        } else {
            b.POST(HttpRequest.BodyPublishers.ofString("{}")).header("Origin", ORIGIN).header("Content-Type", "application/json");
        }
        if (headers.length > 0) b.headers(headers);
        return f.send(b);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyRouteNeedsASessionOfItsOwnKindWhetherOrNotSignInIsEnforced(boolean enforced) throws Exception {
        f = new ManagementFixture(enforced);
        f.firm(1001L, "Firm A");
        long trader = f.trader(1001L, "t@a.test", "TRADER");
        f.trader(1001L, "v@a.test", "VIEWER");
        f.trader(1001L, "boss@a.test", "FIRM_ADMIN");
        String key = db(c -> f.service.issueApiKey(c, 1001L, trader, "k", true, true, f.adminId, "test")).key();
        String traderCookie = f.signIn("t@a.test");
        String viewerCookie = f.signIn("v@a.test");
        String bossCookie = f.signIn("boss@a.test");
        String demo = f.demoCookie();
        // An admin who has set a password and not entered a code: no session exists, and the sign-in is refused.
        AuthService.IssuedLink link = db(c -> f.service.bootstrapAdmin(c, "second@credo.test", "Second"));
        assertEquals(AuthService.Setup.TOTP_REQUIRED, f.use(link.token(), ADMIN_PASSWORD));
        HttpResponse<String> noCode = f.post("/auth/admin/login", "{\"email\":\"second@credo.test\",\"password\":\""
                + ADMIN_PASSWORD + "\",\"code\":\"000000\"}", null);
        assertEquals(401, noCode.statusCode());
        assertTrue(noCode.headers().allValues("set-cookie").isEmpty());

        long rows = audits();
        int admin = 0;
        int firm = 0;
        for (ManagementRoutes.Route r : ManagementRoutes.ROUTES) {
            String at = r.method() + " " + r.full();
            refused(401, "UNAUTHENTICATED", call(r));
            refused(401, "UNAUTHENTICATED", call(r, "Authorization", "Bearer " + key));
            refused(401, "UNAUTHENTICATED", call(r, "Cookie", "other=1"));
            refused(401, "UNAUTHENTICATED", call(r, "Cookie", AuthRoutes.ADMIN_COOKIE + "=" + auth.Tokens.newToken()));
            refused(401, "UNAUTHENTICATED", call(r, "Cookie", AuthRoutes.SESSION_COOKIE + "=" + auth.Tokens.newToken()));
            if (r.guard() == ManagementRoutes.Guard.ADMIN) {
                admin++;
                for (String cookie : List.of(traderCookie, viewerCookie, bossCookie, demo)) {
                    refused(401, "UNAUTHENTICATED", call(r, "Cookie", cookie));
                    refused(401, "UNAUTHENTICATED", call(r, "Cookie", cookie.replace(AuthRoutes.SESSION_COOKIE,
                            AuthRoutes.ADMIN_COOKIE)));
                }
            } else {
                firm++;
                f.monotonic += 120L * SECOND;   // past the cap on refused rows
                for (String cookie : List.of(traderCookie, viewerCookie, demo)) {
                    refused(403, "FORBIDDEN", call(r, "Cookie", cookie));
                }
                refused(401, "UNAUTHENTICATED", call(r, "Cookie", f.adminCookie));
                refused(401, "UNAUTHENTICATED", call(r, "Cookie", f.adminCookie.replace(AuthRoutes.ADMIN_COOKIE,
                        AuthRoutes.SESSION_COOKIE)));
            }
            HttpResponse<String> in = call(r, "Cookie", r.guard() == ManagementRoutes.Guard.ADMIN ? f.adminCookie : bossCookie);
            assertFalse(Set.of(401, 403, 500, 503).contains(in.statusCode()), at + " " + in.statusCode() + " " + in.body());
            assertEquals("no-store", in.headers().firstValue("cache-control").orElse(null), at);
        }
        assertTrue(admin >= 24 && firm >= 13, admin + " admin and " + firm + " firm routes");
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM admin_audit WHERE audit_id > " + rows
                + " AND actor_trader_id IS NOT NULL AND actor_kind = 'TRADER' AND outcome <> 'REFUSED'"));
        assertEquals(Integer.toString(2 * firm), TestDatabase.queryOne("SELECT count(*) FROM admin_audit"
                + " WHERE actor_kind = 'TRADER' AND reason = 'FORBIDDEN'"), "the trader and the viewer, never the demo");
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry"));
    }

    @Test
    void routesAreUniqueAndEachHasAGuardAndOneBody() {
        Set<String> seen = new HashSet<>();
        for (ManagementRoutes.Route r : ManagementRoutes.ROUTES) {
            assertTrue(seen.add(r.method() + " " + r.full()), r.full());
            assertNotNull(r.guard());
            assertTrue((r.read() == null) != (r.action() == null), r.full());
            assertEquals("GET".equals(r.method()), r.read() != null, r.full());
        }
        for (String added : List.of("participants/#/suspend", "participants/#/reactivate", "participants/#/close", "demo/reset")) {
            assertTrue(seen.contains("POST /api/admin/" + added), added);
        }
    }

    @Test
    void postsNeedAnAllowedOriginJsonAndASmallBody() throws Exception {
        f = new ManagementFixture(false);
        long before = audits();
        for (ManagementRoutes.Route r : ManagementRoutes.ROUTES) {
            if (r.action() == null) continue;
            for (String[] headers : new String[][]{{"Content-Type", "application/json"},
                    {"Content-Type", "application/json", "Origin", "https://evil.example"},
                    {"Origin", ORIGIN}, {"Origin", ORIGIN, "Content-Type", "text/plain"}}) {
                refused(403, "FORBIDDEN", f.send(f.request(concrete(r)).POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .headers(headers).header("Cookie", f.adminCookie)));
            }
            refused(413, "PAYLOAD_TOO_LARGE", f.post(concrete(r), " ".repeat(5_000), f.adminCookie));
        }
        assertEquals(before, audits());
        refused(400, "UNKNOWN_FIELD", f.admin("participants/1001/ledger", "{\"evil\":1}"));
        refused(400, "BAD_REQUEST", f.admin("participants", "not json"));
        refused(400, "BAD_REQUEST", f.admin("participants", "[]"));
        assertEquals(400, f.get("/api/admin/audit?evil=1", f.adminCookie).statusCode());
        assertEquals(400, f.get("/api/admin/audit?limit=1&limit=2", f.adminCookie).statusCode());
        assertEquals(400, f.get("/api/admin/requests?status=EVIL", f.adminCookie).statusCode());
    }

    @Test
    void unknownPathsAre404AndWrongMethods405() throws Exception {
        f = new ManagementFixture(false);
        for (String path : List.of("/api/admin", "/api/admin/", "/api/admin/nothing", "/api/admin/traders/0/role",
                "/api/admin/traders/x/role", "/api/admin/keys/abc/revoke", "/api/administrator", "/api/firm/",
                "/api/firm/participants/1/limits", "/api/firm/participants/1/suspend", "/api/firm/participants/1/close",
                "/api/firm/demo/reset", "/api/firm/participants/1/reactivate", "/api/firm/suspend", "/api/firm/close")) {
            assertEquals(404, f.post(path, "{}", f.adminCookie).statusCode(), path);
        }
        HttpResponse<String> r = f.post("/api/admin/audit", "{}", f.adminCookie);
        assertEquals(405, r.statusCode());
        assertEquals("GET", r.headers().firstValue("allow").orElse(null));
        r = f.send(f.request("/api/admin/limits/default").DELETE());
        assertEquals(405, r.statusCode());
        assertEquals("GET, POST", r.headers().firstValue("allow").orElse(null));
    }

    @Test
    void anAddressAndALoginAreLimited() throws Exception {
        f = new ManagementFixture(false);
        f.freezeLimiter = true;
        List<Integer> answers = new ArrayList<>();
        for (int i = 0; i < 21; i++) answers.add(f.admin("traders/77/sign-out", "{}").statusCode());
        assertEquals(20, answers.stream().filter(s -> s == 404).count());
        assertEquals(429, answers.get(20), "20 actions in a burst for one login");
        for (int i = 0; i < 19; i++) assertEquals(200, f.get("/api/admin/audit", f.adminCookie).statusCode());
        HttpResponse<String> r = f.get("/api/admin/audit", f.adminCookie);
        refused(429, "RATE_LIMITED", r);
        assertEquals("1", r.headers().firstValue("retry-after").orElse(null));
        refused(429, "RATE_LIMITED", f.get("/api/firm", null));
        assertEquals(3, f.management.counts().rateLimited());
    }

    @Test
    void aLaneOpensItsConnectionOnFirstUseAndKeepsIt() throws Exception {
        f = new ManagementFixture(false);
        refused(401, "UNAUTHENTICATED", f.get("/api/admin/audit", null));
        assertEquals(0, f.connections.get(), "nobody has administered this venue");
        for (int i = 0; i < 3; i++) f.adminGet("audit");
        assertEquals(1, f.connections.get());
        f.firm(1001L, "Firm A");
        f.trader(1001L, "boss@a.test", "FIRM_ADMIN");
        f.ok(200, f.get("/api/firm", f.signIn("boss@a.test")));
        assertEquals(2, f.connections.get());
        TestDatabase.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = current_database()"
                + " AND pid <> pg_backend_pid() AND usename = current_user");
        f.adminGet("audit");
        assertEquals(3, f.connections.get(), "a dead idle connection is found before it is used");
    }

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for " + what);
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }

    /** Both lanes held by a row lock: the rest of the port answers, the 17th request is BUSY, a wait ends in 503. */
    @Test
    void heldLanesBlockNothingElseAndAWaitEndsWithNothingWritten() throws Exception {
        f = new ManagementFixture(false);
        f.firm(1001L, "Firm A");
        long trader = f.trader(1001L, "t@a.test", "TRADER");
        f.trader(1001L, "boss@a.test", "FIRM_ADMIN");
        String boss = f.signIn("boss@a.test");
        long rows = audits();
        try (Connection holder = TestDatabase.database().connect(); Statement s = holder.createStatement()) {
            holder.setAutoCommit(false);
            s.execute("SELECT 1 FROM participant WHERE participant_id = 1001 FOR NO KEY UPDATE");
            CompletableFuture<HttpResponse<String>> admin = CompletableFuture.supplyAsync(() ->
                    f.admin("traders/" + trader + "/disable", "{}"));
            CompletableFuture<HttpResponse<String>> firm = CompletableFuture.supplyAsync(() ->
                    f.post("/api/firm/traders/" + trader + "/disable", "{}", boss));
            await("both lanes busy", () -> f.management.pending() == 2);
            long started = System.nanoTime();
            assertEquals(200, f.get("/health", null).statusCode());
            assertEquals(200, f.get("/auth/admin/session", f.adminCookie).statusCode());
            assertTrue(System.nanoTime() - started < 2_000_000_000L, "neither waited for a lane");
            List<CompletableFuture<HttpResponse<String>>> queued = new ArrayList<>();
            for (int i = 0; i < 15; i++) {
                queued.add(f.http.sendAsync(f.request("/api/admin/audit").header("Cookie", f.adminCookie).GET().build(),
                        HttpResponse.BodyHandlers.ofString()));
            }
            await("a full lane", () -> f.management.pending() == 17);
            HttpResponse<String> full = f.get("/api/admin/audit", f.adminCookie);
            refused(503, "BUSY", full);
            assertEquals("1", full.headers().firstValue("retry-after").orElse(null));
            refused(503, "BUSY", admin.get(20, TimeUnit.SECONDS));
            refused(503, "BUSY", firm.get(20, TimeUnit.SECONDS));
            for (var q : queued) assertEquals(200, q.get(20, TimeUnit.SECONDS).statusCode());
            holder.rollback();
        }
        assertEquals(rows, audits());
        assertEquals("ACTIVE", TestDatabase.queryOne("SELECT status FROM trader WHERE trader_id = " + trader));
        assertEquals(1, f.management.counts().busy());
    }

    @Test
    void anUnreachableDatabaseIs503() throws Exception {
        boolean[] down = {false};
        f = new ManagementFixture(false, () -> {
            if (down[0]) throw new SQLException("down", "08001");
            return TestDatabase.database().connect();
        });
        down[0] = true;
        refused(503, "DATABASE_UNAVAILABLE", f.get("/api/admin/audit", f.adminCookie));
        down[0] = false;
        f.adminGet("audit");
    }

    /** F19: the commit happened and its answer was lost. It is not run again, and the same requestId finds the entry. */
    @Test
    void aCommitWhoseAnswerIsLostIsUnknownAndNeverRepeated() throws Exception {
        boolean[] lose = {false};
        f = new ManagementFixture(false, () -> {
            Connection real = TestDatabase.database().connect();
            return (Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (p, m, args) -> {
                        try {
                            Object out = m.invoke(real, args);
                            if (m.getName().equals("commit") && lose[0] && Long.parseLong(TestDatabase.queryOne(
                                    "SELECT count(*) FROM ledger_entry")) > 0) {
                                lose[0] = false;
                                throw new SQLException("gone", "08006");
                            }
                            return out;
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        });
        f.firm(1001L, "Firm A");
        lose[0] = true;
        String body = deposit(java.util.UUID.randomUUID(), 500L);
        refused(503, "OUTCOME_UNKNOWN", f.admin("participants/1001/ledger", body));
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry"));
        JsonNode again = f.ok(200, f.admin("participants/1001/ledger", body));
        assertTrue(again.path("repeated").asBoolean());
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry"));
    }

    @Test
    void healthCountsAndNamesNobody() throws Exception {
        f = new ManagementFixture(false);
        f.admin("traders/1/disable", "{}");
        f.firm(1001L, "Firm A");
        f.trader(1001L, "t@a.test", "TRADER");
        refused(403, "FORBIDDEN", f.get("/api/firm", f.signIn("t@a.test")));
        refused(403, "FORBIDDEN", f.get("/api/firm", f.demoCookie()));
        String health = f.get("/health", null).body();
        assertTrue(health.contains("\"management\":{\"refused\":"), health);
        assertEquals(1, f.management.counts().refusedNotAudited(), "the demo's");
        for (String s : List.of("t@a.test", "Firm A", ADMIN_EMAIL, "1001")) assertFalse(health.contains(s), s);
    }
}
