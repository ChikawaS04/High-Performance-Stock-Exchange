package http;

import auth.AuthService;
import com.fasterxml.jackson.databind.JsonNode;
import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static http.ManagementFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/** The firm API against D2's two lists (P24-7a): each thing a firm admin can do, and each it cannot. */
@RequiresTestDatabase
class FirmRoutesTest {

    private ManagementFixture f;
    private long boss;
    private long trader;
    private long foreign;
    private String cookie;

    @BeforeEach
    void start() throws Exception {
        f = new ManagementFixture(false);
        f.firm(1001L, "Firm A");
        f.firm(1002L, "Firm B");
        boss = f.trader(1001L, "boss@a.test", "FIRM_ADMIN");
        trader = f.trader(1001L, "t@a.test", "TRADER");
        foreign = f.trader(1002L, "x@b.test", "TRADER");
        cookie = f.signIn("boss@a.test");
    }

    @AfterEach
    void stop() throws Exception {
        f.close();
    }

    private HttpResponse<String> firm(String path, String body) {
        return f.post("/api/firm/" + path, body, cookie);
    }

    private JsonNode read(String path) {
        return f.ok(200, f.get("/api/firm" + path, cookie));
    }

    private String key(long participant, long of) {
        return db(c -> f.service.issueApiKey(c, participant, of, "k", true, true, f.adminId, "test")).keyId();
    }

    @Test
    void whatAFirmAdminCanDo() {
        JsonNode added = f.ok(201, firm("traders", "{\"displayName\":\"New\",\"email\":\"new@a.test\",\"role\":\"VIEWER\"}"));
        long id = added.path("traderId").asLong();
        assertEquals(AuthService.Setup.PASSWORD_SET, f.use(added.path("setupLink").path("token").asText(), PASSWORD));
        assertTrue(lastAudit().startsWith("TRADER_ADDED trader " + id + " OK p=1001"), lastAudit());
        assertEquals("FIRM_ADMIN " + boss, TestDatabase.queryOne("SELECT actor_kind || ' ' || actor_trader_id FROM"
                + " admin_audit ORDER BY audit_id DESC LIMIT 1"));
        for (String role : List.of("TRADER", "VIEWER", "TRADER", "FIRM_ADMIN", "TRADER")) {
            assertEquals(role, f.ok(200, firm("traders/" + id + "/role", "{\"role\":\"" + role + "\"}")).path("role").asText());
        }
        f.ok(200, firm("traders/" + id + "/disable", "{}"));
        f.ok(200, firm("traders/" + id + "/enable", "{}"));
        String other = f.signIn("new@a.test");
        assertEquals(1, f.ok(200, firm("traders/" + id + "/sign-out", "{}")).path("sessionsEnded").asInt());
        assertFalse(f.live(other));
        JsonNode reset = f.ok(200, firm("traders/" + id + "/setup-link", "{}"));
        assertEquals("RESET", reset.path("setupLink").path("purpose").asText());
        assertNull(f.signIn("new@a.test"));
        f.ok(200, firm("keys/" + key(1001L, trader) + "/revoke", "{}"));
        assertEquals("REVOKED", read("/keys").path("keys").get(0).path("status").asText());

        f.ok(201, f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 700L)));
        assertEquals(3, read("/traders").path("traders").size());
        JsonNode firm = read("");
        assertEquals("Firm A", firm.path("name").asText());
        assertEquals(10_000, firm.path("limits").path("maxOrderQuantity").path("value").asInt());
        assertEquals(700L, read("/ledger").path("entries").get(0).path("cashDelta").asLong());
        assertEquals(1001L, read("/statement?date=" + DAY).path("participant").path("participantId").asLong());
        assertEquals(1001L, read("/orders/open").path("participantId").asLong());
        assertTrue(read("/audit").path("audit").size() > 5);
    }

    @Test
    void whatItCannotDo() {
        String key = key(1001L, trader);
        // money, limits, keys, and anything at venue level: there is no such route
        for (String path : List.of("limits", "keys", "ledger", "suspend", "close", "reactivate", "name", "kind", "cancel",
                "orders/open", "traders/" + trader + "/trading-right", "traders/" + trader + "/cancel", "requests", "demo/reset")) {
            HttpResponse<String> r = firm(path, "{}");
            assertTrue(r.statusCode() == 404 || r.statusCode() == 405, path + " " + r.statusCode());
        }
        for (String path : List.of("requests", "participants", "audit", "limits/default", "participants/1001",
                "participants/1001/ledger")) {
            refused(401, "UNAUTHENTICATED", f.get("/api/admin/" + path, cookie));
        }
        refused(401, "UNAUTHENTICATED", f.post("/api/admin/participants/1001/ledger", deposit(UUID.randomUUID(), 1L), cookie));
        // a new firm admin, or another one's password
        refused(400, "OUT_OF_BOUNDS", "role", firm("traders", "{\"displayName\":\"N\",\"email\":\"n@a.test\",\"role\":\"FIRM_ADMIN\"}"));
        refused(400, "BAD_REQUEST", "email", firm("traders", "{\"displayName\":\"N\",\"role\":\"TRADER\"}"));
        long second = f.trader(1001L, "boss2@a.test", "FIRM_ADMIN");
        refused(403, "FORBIDDEN", firm("traders/" + second + "/setup-link", "{}"));
        refused(403, "FORBIDDEN", firm("traders/" + boss + "/setup-link", "{}"));
        // another firm's people and keys: the answer an unknown id gets
        String theirs = key(1002L, foreign);
        for (String path : List.of("role", "disable", "enable", "setup-link", "sign-out")) {
            String body = path.equals("role") ? "{\"role\":\"VIEWER\"}" : "{}";
            HttpResponse<String> known = firm("traders/" + foreign + "/" + path, body);
            HttpResponse<String> unknown = firm("traders/99999/" + path, body);
            refused(404, "NOT_FOUND", known);
            assertEquals(unknown.body(), known.body());
        }
        refused(404, "NOT_FOUND", firm("keys/" + theirs + "/revoke", "{}"));
        assertEquals("ACTIVE", TestDatabase.queryOne("SELECT status FROM trader WHERE trader_id = " + foreign));
        assertEquals("2", TestDatabase.queryOne("SELECT count(*) FROM api_key WHERE revoked_ts IS NULL"));
        assertNotNull(key);
        assertEquals("6", TestDatabase.queryOne("SELECT count(*) FROM admin_audit WHERE reason = 'NOT_FOUND'"),
                "the attempts on another firm, not those on an unknown id");
        assertFalse(read("/audit").toString().contains("NOT_FOUND"), "which would tell the firm that the id exists");
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry"));
    }

    @Test
    void anEmailInUseSaysNothingOfWhere() {
        refused(409, "EMAIL_IN_USE", firm("traders", "{\"displayName\":\"N\",\"email\":\"X@b.test\",\"role\":\"TRADER\"}"));
        assertEquals("TRADER_ADDED REFUSED EMAIL_IN_USE p=1001 ->", lastAudit());
    }

    @Test
    void theLastAdminStaysAndADemotedOneDoesNoMore() {
        refused(409, "LAST_FIRM_ADMIN", firm("traders/" + boss + "/role", "{\"role\":\"TRADER\"}"));
        refused(409, "LAST_FIRM_ADMIN", firm("traders/" + boss + "/disable", "{}"));
        f.ok(200, firm("traders/" + trader + "/role", "{\"role\":\"FIRM_ADMIN\"}"));
        f.ok(200, firm("traders/" + boss + "/role", "{\"role\":\"TRADER\"}"));
        refused(403, "FORBIDDEN", firm("traders/" + trader + "/disable", "{}"));
        TestDatabase.execute("UPDATE participant SET status = 'SUSPENDED' WHERE participant_id = 1001");
        refused(401, "UNAUTHENTICATED", f.get("/api/firm", cookie));
    }

    @Test
    void theFirmsTrailShowsTheVenueAdminWithoutNameOrAddress() {
        f.ok(200, f.admin("participants/1001/limits", LIMITS));
        f.admin("participants/1001/traders", "{\"displayName\":\"N\",\"email\":\"x@b.test\",\"role\":\"TRADER\"}");   // refused
        JsonNode newest = read("/audit").path("audit").get(0);
        assertEquals("LIMITS_CHANGED", newest.path("action").asText(), "a refused venue admin is not the firm's business");
        assertEquals("ADMIN", newest.path("actor").asText());
        for (String hidden : List.of("adminId", "clientKey", "participantId")) assertTrue(newest.path(hidden).isMissingNode(), hidden);
    }
}
