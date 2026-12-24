package http;

import auth.AuthService;
import com.fasterxml.jackson.databind.JsonNode;
import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import util.VenueStatus;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static http.ManagementFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/** What a venue admin does over HTTP (P24-7a): every transition of the three designs, allowed and refused, with its audit row. */
@RequiresTestDatabase
class ManagementActionsTest {

    private static final long FIRM = 1001L;
    private ManagementFixture f;

    @BeforeEach
    void start() throws Exception {
        f = new ManagementFixture(false);
        TestDatabase.execute("ALTER SEQUENCE participant_id_seq RESTART WITH 5001");
        f.firm(FIRM, "Firm A");
    }

    @AfterEach
    void stop() throws Exception {
        f.close();
    }

    private static String one(String sql) {
        return TestDatabase.queryOne(sql);
    }

    private static String status(long trader) {
        return one("SELECT status FROM trader WHERE trader_id = " + trader);
    }

    /** Refused, nothing changed but one REFUSED row naming the target and the code. */
    private void refusedAndAudited(int status, String code, String action, String target, HttpResponse<String> r) {
        refused(status, code, r);
        assertEquals(action + " " + target + " REFUSED " + code, lastAudit().replaceAll(" p=[0-9]+", "").replace(" ->", ""));
    }

    // ------------------------------------------------------------------ requests

    @Test
    void approvingAFirmMakesItItsAccountItsAdminItsLimitsAndItsFirstDeposit() {
        long id = f.request("FIRM", "Boss@New.test", f.now + SECOND);
        assertEquals("PENDING", f.adminGet("requests/" + id).path("status").asText());
        JsonNode r = f.ok(200, f.admin("requests/" + id + "/approve", "{\"limits\":" + LIMITS
                + ",\"deposit\":{\"kind\":\"CASH_DEPOSIT\",\"amount\":10000000000}}"));
        long p = r.path("participantId").asLong();
        assertEquals(5001L, p);
        assertEquals("MEMBER", r.path("accessType").asText());
        assertEquals("FIRM_ADMIN", r.path("trader").path("role").asText());
        assertEquals("INVITED", r.path("trader").path("status").asText());
        assertEquals(50, r.path("limits").path("maxOrderQuantity").path("value").asInt());
        assertEquals("PARTICIPANT", r.path("limits").path("maxOrderQuantity").path("source").asText());
        assertEquals("DEFAULT", r.path("limits").path("maxOrderNotional").path("source").asText());
        assertEquals("Requested Firm EXTERNAL FIRM MEMBER ACTIVE", one("SELECT name || ' ' || participant_type || ' ' || kind"
                + " || ' ' || access_type || ' ' || status FROM participant WHERE participant_id = " + p));
        assertEquals(DAY + " CASH_DEPOSIT 10000000000", one("SELECT business_date || ' ' || kind || ' ' || cash_delta FROM ledger_entry"));
        assertEquals("APPROVED " + p + " " + f.adminId, one("SELECT status || ' ' || participant_id || ' '"
                + " || decided_by_admin_id FROM access_request"));
        assertEquals("REQUEST_APPROVED access_request " + id + " OK p=" + p + " {\"status\": \"PENDING\"} -> {\"status\":"
                + " \"APPROVED\", \"participantId\": " + p + "}", lastAudit());
        assertEquals(List.of("PARTICIPANT_CREATED", "TRADER_ADDED", "LIMITS_CHANGED", "LEDGER_DEPOSIT", "REQUEST_APPROVED"),
                TestDatabase.rows("SELECT action FROM admin_audit WHERE participant_id = " + p + " ORDER BY audit_id"));
        assertEquals(1, f.riskReads.get());

        String link = r.path("trader").path("setupLink").path("token").asText();
        assertEquals(AuthService.Setup.PASSWORD_SET, f.use(link, PASSWORD));
        assertNotNull(f.signIn("boss@new.test"));
        refusedAndAudited(409, "NOT_PENDING", "REQUEST_APPROVED", "access_request " + id,
                f.admin("requests/" + id + "/approve", "{}"));
    }

    @Test
    void approvingAnIndividualGivesOneTrader() {
        long id = f.request("INDIVIDUAL", "solo@x.test", f.now + SECOND);
        JsonNode r = f.ok(200, f.admin("requests/" + id + "/approve", "{}"));
        assertEquals("TRADER", r.path("trader").path("role").asText());
        assertEquals("Requester Name", one("SELECT name FROM participant WHERE participant_id = 5001"));
        // Another person of the same name: the admin gives the participant a name of its own.
        long twin = f.request("INDIVIDUAL", "solo2@x.test", f.now + SECOND);
        refused(409, "NAME_IN_USE", f.admin("requests/" + twin + "/approve", "{}"));
        f.ok(200, f.admin("requests/" + twin + "/approve", "{\"name\":\"Requester Name (2)\"}"));
    }

    @Test
    void anApprovalThatFailsLeavesNothing() {
        f.trader(FIRM, "taken@a.test", "TRADER");
        long id = f.request("FIRM", "TAKEN@a.test", f.now + SECOND);
        refusedAndAudited(409, "EMAIL_IN_USE", "REQUEST_APPROVED", "access_request " + id,
                f.admin("requests/" + id + "/approve", "{}"));
        long ok = f.request("FIRM", "free@a.test", f.now + SECOND);
        refused(400, "OUT_OF_BOUNDS", "maxOrderQuantity", f.admin("requests/" + ok + "/approve",
                "{\"limits\":" + LIMITS.replace("50", "0") + "}"));
        refused(400, "OUT_OF_BOUNDS", "symbol", f.admin("requests/" + ok + "/approve",
                "{\"deposit\":{\"kind\":\"SECURITIES_DEPOSIT\",\"symbol\":\"NOPE\",\"quantity\":1}}"));
        f.session = 0L;   // the last thing an approval writes, refused
        refused(409, "NO_BUSINESS_DATE", f.admin("requests/" + ok + "/approve",
                "{\"deposit\":{\"kind\":\"CASH_DEPOSIT\",\"amount\":1}}"));
        assertEquals("3", one("SELECT count(*) FROM participant"));
        assertEquals("2", one("SELECT count(*) FROM access_request WHERE status = 'PENDING'"));
        assertEquals("0", one("SELECT count(*) FROM admin_audit WHERE participant_id >= 5001"));
        assertEquals("0", one("SELECT count(*) FROM ledger_entry"));
    }

    @Test
    void aRejectionKeepsItsReasonAndErasesThePersonAfterNinetyDays() {
        long id = f.request("FIRM", "no@x.test", f.now + 1_000L * SECOND);
        assertThrows(IllegalStateException.class, () -> f.request("FIRM", "NO@x.test", f.now + SECOND), "one at a time");
        refused(400, "BAD_REQUEST", "reason", f.admin("requests/" + id + "/reject", "{}"));
        refused(400, "OUT_OF_BOUNDS", "reason", f.admin("requests/" + id + "/reject", "{\"reason\":\"" + "x".repeat(501) + "\"}"));
        f.ok(200, f.admin("requests/" + id + "/reject", "{\"reason\":\"incomplete\"}"));
        assertEquals("REQUEST_REJECTED access_request " + id + " OK {\"status\": \"PENDING\"} -> {\"status\": \"REJECTED\"}", lastAudit());
        refused(409, "NOT_PENDING", f.admin("requests/" + id + "/reject", "{\"reason\":\"again\"}"));
        refused(409, "NOT_PENDING", f.admin("requests/" + id + "/approve", "{}"));
        f.request("FIRM", "no@x.test", f.now + SECOND);   // a new one may be made
        f.now += 89L * 86_400L * SECOND;
        db(c -> f.service.sweep(c));
        assertEquals("no@x.test", one("SELECT email FROM access_request WHERE request_id = " + id));
        f.now += 86_400L * SECOND;
        db(c -> f.service.sweep(c));
        assertEquals("REJECTED incomplete", one("SELECT concat_ws(' ', status, decision_reason, firm_name, contact_name, email,"
                + " country, intended_use) FROM access_request WHERE request_id = " + id));
    }

    @Test
    void aRequestThatRanOutIsExpiredBeforeAnySweep() {
        long id = f.request("INDIVIDUAL", "late@x.test", f.now);
        assertEquals("EXPIRED", f.adminGet("requests/" + id).path("status").asText());
        assertEquals(1, f.adminGet("requests?status=EXPIRED").path("requests").size());
        assertEquals(0, f.adminGet("requests?status=PENDING").path("requests").size());
        refused(409, "NOT_PENDING", f.admin("requests/" + id + "/approve", "{}"));
        assertEquals("PENDING", one("SELECT status FROM access_request"));
        db(c -> f.service.sweep(c));
        assertEquals("EXPIRED", one("SELECT status FROM access_request"));
        refused(404, "NOT_FOUND", f.get("/api/admin/requests/999", f.adminCookie));
    }

    // ------------------------------------------------------------------ participants and traders

    @Test
    void aParticipantIsAMemberAndNoSponsorIsTaken() {
        String body = "{\"name\":\"CREDO Liquidity\",\"kind\":\"FIRM\",\"trader\":{\"displayName\":\"Maker\",\"role\":\"TRADER\"}%s}";
        for (String extra : List.of(",\"sponsorParticipantId\":1", ",\"accessType\":\"SPONSORED\"", ",\"sponsor\":null")) {
            refused(400, "UNKNOWN_FIELD", f.admin("participants", body.formatted(extra)));
        }
        JsonNode r = f.ok(201, f.admin("participants", body.formatted("")));
        assertEquals("MEMBER", r.path("accessType").asText());
        assertEquals("ACTIVE", r.path("trader").path("status").asText(), "no email: it only uses API keys");
        assertTrue(r.path("trader").path("setupLink").isMissingNode());
        assertEquals("1", one("SELECT count(*) FROM participant WHERE participant_id = 5001 AND access_type = 'MEMBER'"
                + " AND sponsor_participant_id IS NULL"));
        refused(409, "NAME_IN_USE", f.admin("participants", body.formatted("").replace("CREDO", "credo")));
        assertEquals("PARTICIPANT_CREATED REFUSED NAME_IN_USE ->", lastAudit());
        refused(400, "BAD_REQUEST", "email", f.admin("participants", "{\"name\":\"N\",\"kind\":\"FIRM\",\"trader\":"
                + "{\"displayName\":\"B\",\"role\":\"FIRM_ADMIN\"}}"));
        refused(400, "OUT_OF_BOUNDS", "role", f.admin("participants", "{\"name\":\"N\",\"kind\":\"INDIVIDUAL\",\"trader\":"
                + "{\"displayName\":\"B\",\"email\":\"b@n.test\",\"role\":\"VIEWER\"}}"));
        assertEquals(4, f.adminGet("participants").path("participants").size());
        JsonNode page = f.adminGet("participants?limit=2");
        assertEquals(2L, page.path("next").asLong());
        assertEquals(FIRM, f.adminGet("participants?limit=2&after=2").path("participants").get(0).path("participantId").asLong());
    }

    @Test
    void aTradersLifeInvitedActiveResetDisabledEnabled() {
        JsonNode r = f.ok(201, f.admin("participants/1001/traders",
                "{\"displayName\":\"Al\",\"email\":\"al@a.test\",\"role\":\"TRADER\"}"));
        long id = r.path("traderId").asLong();
        String first = r.path("setupLink").path("token").asText();
        assertEquals("TRADER_ADDED trader " + id + " OK p=1001 -> {\"role\": \"TRADER\", \"status\": \"INVITED\","
                + " \"tradingAllowed\": true}", lastAudit());
        refusedAndAudited(409, "EMAIL_IN_USE", "TRADER_ADDED", "participant 1001", f.admin("participants/1001/traders",
                "{\"displayName\":\"Al\",\"email\":\"AL@a.test\",\"role\":\"TRADER\"}"));

        // A new invite voids the old link.
        r = f.ok(200, f.admin("traders/" + id + "/setup-link", "{}"));
        assertEquals("INVITE", r.path("setupLink").path("purpose").asText());
        assertEquals(AuthService.Setup.INVALID_LINK, f.use(first, PASSWORD));
        assertEquals(AuthService.Setup.PASSWORD_SET, f.use(r.path("setupLink").path("token").asText(), PASSWORD));
        assertEquals("ACTIVE", status(id));

        // A reset ends the password, the lockout and every session at once.
        String cookie = f.signIn("al@a.test");
        TestDatabase.execute("UPDATE trader_credential SET locked_until_ts = " + (f.now + SECOND) + " WHERE trader_id = " + id);
        assertTrue(f.adminGet("participants/1001").path("traders").get(0).path("lockedUntilTs").isNumber());
        r = f.ok(200, f.admin("traders/" + id + "/setup-link", "{}"));
        assertEquals("RESET", r.path("setupLink").path("purpose").asText());
        assertFalse(f.live(cookie));
        assertNull(f.signIn("al@a.test"));
        String reset = r.path("setupLink").path("token").asText();

        // Disabled with a link out: the link is void, and enabling gives an INVITED login again.
        f.ok(200, f.admin("traders/" + id + "/disable", "{}"));
        assertEquals("TRADER_DISABLED trader " + id + " OK p=1001 {\"role\": \"TRADER\", \"status\": \"ACTIVE\","
                + " \"tradingAllowed\": true} -> {\"role\": \"TRADER\", \"status\": \"DISABLED\", \"tradingAllowed\": true}", lastAudit());
        refused(409, "ALREADY_DISABLED", f.admin("traders/" + id + "/disable", "{}"));
        refused(409, "DISABLED", f.admin("traders/" + id + "/setup-link", "{}"));
        assertEquals(AuthService.Setup.INVALID_LINK, f.use(reset, PASSWORD));
        assertEquals("INVITED", f.ok(200, f.admin("traders/" + id + "/enable", "{}")).path("status").asText());
        refusedAndAudited(409, "NOT_DISABLED", "TRADER_ENABLED", "trader " + id, f.admin("traders/" + id + "/enable", "{}"));
        assertEquals(AuthService.Setup.INVALID_LINK, f.use(reset, PASSWORD));

        // With a password, disable and enable give ACTIVE back; no session survives.
        r = f.ok(200, f.admin("traders/" + id + "/setup-link", "{}"));
        f.use(r.path("setupLink").path("token").asText(), PASSWORD);
        cookie = f.signIn("al@a.test");
        f.ok(200, f.admin("traders/" + id + "/disable", "{}"));
        assertFalse(f.live(cookie));
        assertEquals("ACTIVE", f.ok(200, f.admin("traders/" + id + "/enable", "{}")).path("status").asText());
        assertFalse(f.live(cookie));

        cookie = f.signIn("al@a.test");
        assertEquals(1, f.ok(200, f.admin("traders/" + id + "/sign-out", "{}")).path("sessionsEnded").asInt());
        assertFalse(f.live(cookie));
        assertNotNull(f.signIn("al@a.test"), "the password still holds");
        refused(404, "NOT_FOUND", f.admin("traders/999/disable", "{}"));
    }

    @Test
    void rolesAndTheLastFirmAdmin() {
        long boss = f.trader(FIRM, "boss@a.test", "FIRM_ADMIN");
        long two = f.trader(FIRM, "two@a.test", "TRADER");
        refusedAndAudited(409, "LAST_FIRM_ADMIN", "TRADER_ROLE_CHANGED", "trader " + boss,
                f.admin("traders/" + boss + "/role", "{\"role\":\"TRADER\"}"));
        refused(409, "LAST_FIRM_ADMIN", f.admin("traders/" + boss + "/disable", "{}"));
        f.ok(201, f.admin("participants/1001/traders",
                "{\"displayName\":\"I\",\"email\":\"i@a.test\",\"role\":\"FIRM_ADMIN\"}"));
        refused(409, "LAST_FIRM_ADMIN", f.admin("traders/" + boss + "/disable", "{}"));   // an invited one is not active
        f.ok(200, f.admin("traders/" + two + "/role", "{\"role\":\"FIRM_ADMIN\"}"));
        assertEquals("TRADER_ROLE_CHANGED trader " + two + " OK p=1001 {\"role\": \"TRADER\", \"status\": \"ACTIVE\","
                + " \"tradingAllowed\": true} -> {\"role\": \"FIRM_ADMIN\", \"status\": \"ACTIVE\", \"tradingAllowed\": true}", lastAudit());
        f.ok(200, f.admin("traders/" + boss + "/role", "{\"role\":\"VIEWER\"}"));
        long before = audits();
        f.ok(200, f.admin("traders/" + boss + "/role", "{\"role\":\"VIEWER\"}"));
        assertEquals(before, audits(), "nothing was changed");
        assertFalse(f.ok(200, f.admin("traders/" + two + "/trading-right", "{\"allowed\":false}")).path("tradingAllowed").asBoolean());
        refused(400, "OUT_OF_BOUNDS", "role", f.admin("traders/" + two + "/role", "{\"role\":\"ADMIN\"}"));
        long bot = f.ok(201, f.admin("participants/1001/traders", "{\"displayName\":\"Bot\",\"role\":\"TRADER\"}"))
                .path("traderId").asLong();
        refused(409, "NO_EMAIL", f.admin("traders/" + bot + "/role", "{\"role\":\"FIRM_ADMIN\"}"));
        refused(409, "NO_EMAIL", f.admin("traders/" + bot + "/setup-link", "{}"));
    }

    /** Amendment c. */
    @Test
    void theDemoTheHouseAndAnIndividualHaveTheirOwnRules() {
        long demo = Long.parseLong(one("SELECT trader_id FROM trader WHERE participant_id = 2"));
        String person = "{\"displayName\":\"X\",\"role\":\"TRADER\"}";
        String key = "{\"traderId\":" + demo + ",\"label\":\"k\",\"trade\":true,\"read\":true}";
        String deposit = deposit(UUID.randomUUID(), 1L);
        refused(409, "NOT_ALLOWED", f.admin("participants/2/traders", person));
        refused(409, "NOT_ALLOWED", f.admin("participants/2/keys", key));
        refused(409, "NOT_ALLOWED", f.admin("traders/" + demo + "/role", "{\"role\":\"VIEWER\"}"));
        refused(409, "NOT_ALLOWED", f.admin("traders/" + demo + "/trading-right", "{\"allowed\":false}"));
        refused(409, "NOT_ALLOWED", f.admin("traders/" + demo + "/disable", "{}"));
        refused(409, "NOT_ALLOWED", f.admin("traders/" + demo + "/enable", "{}"));
        refused(409, "NOT_ALLOWED", f.admin("traders/" + demo + "/setup-link", "{}"));
        refused(409, "NOT_ALLOWED", f.admin("participants/2/ledger", deposit));
        refused(409, "NOT_ALLOWED", f.get("/api/admin/participants/2/ledger", f.adminCookie));
        f.ok(200, f.admin("participants/2/limits", LIMITS));
        assertEquals("2 50 null null 0 null", TestDatabase.rows("SELECT * FROM participant_risk_limit").get(0));

        long own = f.ok(201, f.admin("participants/1/traders", person)).path("traderId").asLong();
        f.ok(201, f.admin("participants/1/keys", key.replace(":" + demo, ":" + own)));
        refused(409, "NOT_ALLOWED", f.admin("participants/1/limits", LIMITS));
        refused(409, "NOT_ALLOWED", f.admin("participants/1/ledger", deposit));
        refused(409, "NOT_ALLOWED", f.get("/api/admin/participants/1/ledger", f.adminCookie));
        assertTrue(f.adminGet("participants/1").path("limits").isNull());

        long solo = f.ok(201, f.admin("participants", "{\"name\":\"Solo\",\"kind\":\"INDIVIDUAL\",\"trader\":"
                + "{\"displayName\":\"S\",\"email\":\"s@s.test\",\"role\":\"TRADER\"}}")).path("trader").path("traderId").asLong();
        for (String role : List.of("VIEWER", "FIRM_ADMIN", "TRADER")) {
            refused(409, "NOT_ALLOWED", f.admin("traders/" + solo + "/role", "{\"role\":\"" + role + "\"}"));
        }
        refused(409, "INDIVIDUAL_HAS_ONE_TRADER", f.admin("participants/5001/traders", person));
        assertEquals("0", one("SELECT count(*) FROM ledger_entry"));
    }

    // ------------------------------------------------------------------ keys

    private HttpResponse<String> issue(long trader, String more) {
        return f.admin("participants/1001/keys", "{\"traderId\":" + trader + ",\"label\":\"bot\",\"trade\":true,\"read\":true" + more + "}");
    }

    private AuthService.ApiPrincipal present(String key) {
        return db(c -> f.service.authenticateApiKey(c, key));
    }

    @Test
    void aKeyIsShownOnceRotatedWithTwoLiveExpiresAndIsRevoked() {
        long id = f.trader(FIRM, "bot@a.test", "TRADER");
        JsonNode first = f.ok(201, issue(id, ""));
        String key = first.path("key").asText();
        String keyId = first.path("keyId").asText();
        String secret = key.substring(key.indexOf('.') + 1);
        assertTrue(present(key).trade());
        assertEquals("API_KEY_ISSUED api_key " + keyId + " OK p=1001 -> {\"read\": true, \"trade\": true, \"traderId\": " + id + "}", lastAudit());
        HttpResponse<String> list = f.get("/api/admin/participants/1001/keys", f.adminCookie);
        assertFalse(list.body().contains(secret));
        assertTrue(f.json(list).path("keys").get(0).path("lastUsedTs").isNumber());

        f.now += SECOND;
        JsonNode second = f.ok(201, issue(id, ",\"expiresTs\":" + (f.now + 100L * SECOND)));
        assertNotNull(present(second.path("key").asText()));
        assertNotNull(present(key), "both live while the client moves");
        refusedAndAudited(409, "KEY_LIMIT", "API_KEY_ISSUED", "participant 1001", issue(id, ""));
        f.now += 100L * SECOND;
        assertNull(present(second.path("key").asText()), "expired");
        assertEquals("EXPIRED", f.adminGet("participants/1001/keys").path("keys").get(0).path("status").asText());
        JsonNode third = f.ok(201, issue(id, ""));   // an expired key does not count
        f.ok(200, f.admin("keys/" + keyId + "/revoke", "{}"));
        assertEquals("API_KEY_REVOKED api_key " + keyId + " OK p=1001 {\"revoked\": false} -> {\"revoked\": true, \"traderId\": "
                + id + "}", lastAudit());
        assertNull(present(key));
        assertNotNull(present(third.path("key").asText()));
        refusedAndAudited(409, "ALREADY_REVOKED", "API_KEY_REVOKED", "api_key " + keyId, f.admin("keys/" + keyId + "/revoke", "{}"));
        refused(404, "NOT_FOUND", f.admin("keys/ck_00000000000000000000/revoke", "{}"));
    }

    @Test
    void whoAndWhatAKeyMayBeFor() {
        long id = f.trader(FIRM, "bot@a.test", "TRADER");
        long viewer = f.trader(FIRM, "v@a.test", "VIEWER");
        f.firm(1002L, "Firm B");
        long other = f.trader(1002L, "x@b.test", "TRADER");
        refused(404, "NOT_FOUND", issue(other, ""));
        refused(404, "NOT_FOUND", issue(999L, ""));
        refused(409, "TRADING_NOT_ALLOWED", issue(viewer, ""));
        f.ok(201, f.admin("participants/1001/keys", "{\"traderId\":" + viewer + ",\"label\":\"r\",\"trade\":false,\"read\":true}"));
        refused(400, "BAD_REQUEST", "trade", f.admin("participants/1001/keys",
                "{\"traderId\":" + id + ",\"label\":\"r\",\"trade\":false,\"read\":false}"));
        refused(400, "OUT_OF_BOUNDS", "expiresTs", issue(id, ",\"expiresTs\":" + f.now));
        refused(400, "OUT_OF_BOUNDS", "expiresTs", issue(id, ",\"expiresTs\":0"));
        String key = f.ok(201, issue(id, "")).path("key").asText();
        f.ok(200, f.admin("traders/" + id + "/trading-right", "{\"allowed\":false}"));
        assertFalse(present(key).trade(), "the right goes with the trader, whatever the key says");
        refused(409, "TRADING_NOT_ALLOWED", issue(id, ""));
        f.ok(200, f.admin("traders/" + id + "/disable", "{}"));
        assertNull(present(key));
        refused(409, "TRADER_INACTIVE", issue(id, ""));
        f.ok(200, f.admin("traders/" + id + "/enable", "{}"));
        assertNotNull(present(key), "a live key works again");
    }

    /** F10: a channel open for days keeps its key's last use fresh, at most once a minute. */
    @Test
    void anOpenChannelsKeyIsInUse() {
        long id = f.trader(FIRM, "bot@a.test", "TRADER");
        String keyId = f.ok(201, issue(id, "")).path("keyId").asText();
        String used = "SELECT coalesce(last_used_ts, 0) FROM api_key";
        assertEquals("0", one(used));
        db(c -> f.service.refreshLive(c, Set.of(), Set.of(keyId)));
        long first = f.now;
        assertEquals(Long.toString(first), one(used));
        f.now += 59L * SECOND;
        db(c -> f.service.refreshLive(c, Set.of(), Set.of(keyId)));
        assertEquals(Long.toString(first), one(used));
        f.now += SECOND;
        db(c -> f.service.refreshLive(c, Set.of(), Set.of(keyId)));
        assertEquals(Long.toString(f.now), one(used));
        TestDatabase.execute("UPDATE api_key SET expires_ts = " + (f.now + 1L));
        assertEquals(1, db(c -> f.service.refreshLive(c, Set.of(), Set.of(keyId))).keys().size());
        f.now += 1L;
        assertEquals(0, db(c -> f.service.refreshLive(c, Set.of(), Set.of(keyId))).keys().size(), "its channels close");
    }

    /** Amendment h: the answers of these creates are never read. */
    @Test
    void aLostLinkOrSecretIsReplacedAndNeverTrapsTheClient() {
        f.admin("participants/1001/traders", "{\"displayName\":\"Al\",\"email\":\"al@a.test\",\"role\":\"TRADER\"}");
        String again = "{\"displayName\":\"Al\",\"email\":\"al@a.test\",\"role\":\"TRADER\"}";
        refused(409, "EMAIL_IN_USE", f.admin("participants/1001/traders", again));
        JsonNode al = f.adminGet("participants/1001").path("traders").get(0);
        assertEquals("INVITED", al.path("status").asText());
        long id = al.path("traderId").asLong();
        String link = f.ok(200, f.admin("traders/" + id + "/setup-link", "{}")).path("setupLink").path("token").asText();
        assertEquals(AuthService.Setup.PASSWORD_SET, f.use(link, PASSWORD));

        issue(id, "");
        issue(id, "");   // both secrets lost
        refused(409, "KEY_LIMIT", issue(id, ""));
        JsonNode keys = f.adminGet("participants/1001/keys").path("keys");
        assertEquals(2, keys.size());
        for (JsonNode k : keys) {
            assertTrue(k.path("lastUsedTs").isNull(), "never used: which key is the lost one can be seen");
            f.ok(200, f.admin("keys/" + k.path("keyId").asText() + "/revoke", "{}"));
        }
        assertNotNull(present(f.ok(201, issue(id, "")).path("key").asText()));
    }

    // ------------------------------------------------------------------ limits

    @Test
    void limitsTakeV17sBoundsOverrideAndGoBackToTheDefault() {
        String[] fields = admin.LimitRules.FIELDS;
        long[] min = {1L, 1L, 1L, 0L, 0L};
        long[] max = {1_000_000L, 1_000_000_000_000_000L, 10_000L, 10_000L, 1_000_000_000L};
        for (String path : List.of("participants/1001/limits", "limits/default")) {
            for (int i = 0; i < fields.length; i++) {
                for (long v : new long[]{min[i], max[i]}) f.ok(200, f.admin(path, limits(fields[i], Long.toString(v))));
                for (long v : new long[]{min[i] - 1L, max[i] + 1L}) {
                    refused(400, "OUT_OF_BOUNDS", fields[i], f.admin(path, limits(fields[i], Long.toString(v))));
                }
                refused(400, "BAD_REQUEST", fields[i], f.admin(path, limits(fields[i], "1.5")));
                refused(400, "BAD_REQUEST", fields[i], f.admin(path, limits("none", "1").replace("\"" + fields[i] + "\":1,", "")
                        .replace(",\"" + fields[i] + "\":1", "")));
            }
        }
        refused(400, "OUT_OF_BOUNDS", "maxOrderQuantity", f.admin("limits/default", limits("maxOrderQuantity", "null")));
        f.ok(200, f.admin("limits/default", limits("maxPosition", "null")));
        assertTrue(lastAudit().startsWith("DEFAULT_LIMITS_CHANGED risk_default 1 OK {\"maxPosition\": "), lastAudit());
        assertTrue(f.adminGet("limits/default").path("maxPosition").isNull());

        JsonNode r = f.ok(200, f.admin("participants/1001/limits", LIMITS));
        assertEquals("{\"value\":50,\"source\":\"PARTICIPANT\"}", r.path("maxOrderQuantity").toString());
        assertEquals("{\"value\":1,\"source\":\"DEFAULT\"}", r.path("maxOrderNotional").toString());
        assertEquals("{\"value\":null,\"source\":\"DEFAULT\"}", r.path("maxPosition").toString());
        r = f.ok(200, f.admin("participants/1001/limits", LIMITS.replace("50", "null").replace(":0", ":null")));
        assertEquals("{\"value\":1,\"source\":\"DEFAULT\"}", r.path("maxOrderQuantity").toString());
    }

    /** Every limit 1 but {@code field}. */
    private static String limits(String field, String value) {
        StringBuilder b = new StringBuilder("{");
        for (String name : admin.LimitRules.FIELDS) {
            b.append(b.length() == 1 ? "" : ",").append('"').append(name).append("\":").append(name.equals(field) ? value : "1");
        }
        return b.append('}').toString();
    }

    // ------------------------------------------------------------------ funding

    @Test
    void aDepositIsOneAuditedEntryAndARepeatFindsIt() {
        UUID id = UUID.randomUUID();
        JsonNode r = f.ok(201, f.admin("participants/1001/ledger", deposit(id, 700L)));
        assertFalse(r.path("repeated").asBoolean());
        assertEquals(DAY, r.path("businessDate").asInt());
        assertEquals("LEDGER_DEPOSIT participant 1001 OK p=1001 -> {\"cash\": 700, \"kind\": \"CASH_DEPOSIT\", \"businessDate\": "
                + DAY + "}", lastAudit());
        assertEquals("1", one("SELECT count(*) FROM ledger_entry e JOIN admin_audit a ON a.audit_id = e.admin_audit_id"));
        long rows = audits();
        JsonNode again = f.ok(200, f.admin("participants/1001/ledger", deposit(id, 700L)));
        assertTrue(again.path("repeated").asBoolean());
        assertEquals(r.path("entryId"), again.path("entryId"));
        assertEquals(rows, audits());
        refused(409, "REQUEST_ID_REUSED", f.admin("participants/1001/ledger", deposit(id, 701L)));
        f.firm(1002L, "Firm B");
        refused(409, "REQUEST_ID_REUSED", f.admin("participants/1002/ledger", deposit(id, 700L)));
        f.ok(201, f.admin("participants/1001/ledger", "{\"requestId\":\"" + UUID.randomUUID()
                + "\",\"kind\":\"SECURITIES_DEPOSIT\",\"symbol\":\"ASML\",\"quantity\":9,\"note\":\"opening shares\"}"));
        JsonNode list = f.adminGet("participants/1001/ledger?limit=1");
        assertEquals("opening shares", list.path("entries").get(0).path("note").asText());
        assertEquals(1, f.adminGet("participants/1001/ledger?before=" + list.path("next").asLong()).path("entries").size());
        assertFalse(one("SELECT string_agg(a::text, ' ') FROM admin_audit a").contains("opening shares"));
        assertEquals(700L, f.adminGet("participants/1001/statement?date=" + DAY).path("ledger").get(0).path("cashDelta").asLong());
    }

    @Test
    void depositsAreBoundedAndNoOtherKindIsTaken() {
        for (String kind : List.of("CLEARING", "DEMO_RESET", "WITHDRAWAL")) {
            refused(400, "OUT_OF_BOUNDS", "kind", f.admin("participants/1001/ledger",
                    deposit(UUID.randomUUID(), 1L).replace("CASH_DEPOSIT", kind)));
        }
        for (long bad : new long[]{0L, -1L, 1_000_000_000_000_001L}) {
            refused(400, "OUT_OF_BOUNDS", "amount", f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), bad)));
        }
        refused(400, "BAD_REQUEST", "requestId", f.admin("participants/1001/ledger", "{\"requestId\":\"1-1-1-1-1\",\"kind\":\"CASH_DEPOSIT\",\"amount\":1}"));
        refused(400, "BAD_REQUEST", "symbol", f.admin("participants/1001/ledger",
                deposit(UUID.randomUUID(), 1L).replace("}", ",\"symbol\":\"ASML\"}")));
        refused(400, "OUT_OF_BOUNDS", "note", f.admin("participants/1001/ledger",
                deposit(UUID.randomUUID(), 1L).replace("}", ",\"note\":\"" + "x".repeat(501) + "\"}")));
        refused(400, "OUT_OF_BOUNDS", "amount", f.admin("participants/1001/ledger",
                deposit(UUID.randomUUID(), -1L).replace("CASH_DEPOSIT", "CASH_WITHDRAWAL")));
        refusedAndAudited(409, "INSUFFICIENT_BUYING_POWER", "LEDGER_WITHDRAWAL", "participant 1001",
                f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 1L).replace("CASH_DEPOSIT", "CASH_WITHDRAWAL")));
        f.ok(201, f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 1_000_000_000_000_000L)));
        refusedAndAudited(409, "OUT_OF_BOUNDS", "LEDGER_DEPOSIT", "participant 1001",
                f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 1L)));
        TestDatabase.execute("UPDATE participant SET status = 'CLOSED' WHERE participant_id = 1001");
        refused(409, "PARTICIPANT_CLOSED", f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 1L)));
    }

    @Test
    void aDepositIsDatedToADateThatIsStillOpen() {
        String at = "SELECT business_date FROM ledger_entry ORDER BY entry_id DESC LIMIT 1";
        f.session = VenueStatus.sessionWord(false, 0, DAY);
        f.ok(201, f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 1L)));
        assertEquals("" + NEXT, one(at), "after the close");
        TestDatabase.execute("INSERT INTO trading_calendar VALUES (20261108, false, 'closed')");
        TestDatabase.execute("INSERT INTO clearing_run (business_date, status, close_outbound_seq, closed_ts) VALUES ("
                + NEXT + ", 'PENDING', 5, 100)");
        f.session = VenueStatus.sessionWord(true, NEXT, DAY);   // the close is recorded, the venue's word is not here yet
        f.ok(201, f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 1L)));
        assertEquals("20261109", one(at), "past the recorded close and the holiday");
    }

    // ------------------------------------------------------------------ the refused-attempt cap

    @Test
    void refusedAttemptsAreCappedPerMinuteAndThenCounted() {
        String sql = "SELECT count(*) FROM admin_audit WHERE outcome = 'REFUSED'";
        for (int i = 0; i < 25; i++) refused(409, "NOT_ALLOWED", f.admin("participants/1/limits", LIMITS));
        assertEquals("20", one(sql));
        assertEquals(25, f.management.counts().refused());
        assertEquals(5, f.management.counts().refusedNotAudited());
        f.ok(200, f.admin("participants/1001/limits", LIMITS));   // what is done is always written
        assertTrue(lastAudit().startsWith("LIMITS_CHANGED participant 1001 OK"), lastAudit());
        f.monotonic += 60L * SECOND;
        refused(409, "NOT_ALLOWED", f.admin("participants/1/limits", LIMITS));
        assertEquals("21", one(sql));
    }

    @Test
    void theAuditIsFilteredAndPaged() {
        f.ok(200, f.admin("participants/1001/limits", LIMITS));
        f.admin("participants/1/limits", LIMITS);
        JsonNode r = f.adminGet("audit?participantId=1001&action=LIMITS_CHANGED").path("audit");
        assertEquals(1, r.size());
        assertEquals(50, r.get(0).path("after").path("maxOrderQuantity").asInt());
        assertTrue(r.get(0).path("before").path("maxOrderQuantity").isNull());
        assertEquals(f.adminId, r.get(0).path("adminId").asLong());
        JsonNode page = f.adminGet("audit?limit=1");
        assertEquals("REFUSED", page.path("audit").get(0).path("outcome").asText());
        assertEquals("OK", f.adminGet("audit?limit=1&before=" + page.path("next").asLong()).path("audit").get(0).path("outcome").asText());
    }

    /** P24-7a-2: enforced, and the stage's accounts not loaded: nothing that needs a live value is done or held. */
    @Test
    void withoutLiveValuesNothingIsWithdrawnOrClosed() throws Exception {
        f.close();
        f = new ManagementFixture(true);
        f.firm(FIRM, "Firm A");
        f.ok(201, f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 10L)));
        refusedAndAudited(409, "LIVE_VALUES_UNAVAILABLE", "LEDGER_WITHDRAWAL", "participant 1001",
                f.admin("participants/1001/ledger", deposit(UUID.randomUUID(), 1L).replace("CASH_DEPOSIT", "CASH_WITHDRAWAL")));
        f.ok(200, f.admin("participants/1001/suspend", "{\"reason\":\"RISK\"}"));
        refusedAndAudited(409, "LIVE_VALUES_UNAVAILABLE", "PARTICIPANT_CLOSED", "participant 1001",
                f.admin("participants/1001/close", "{\"reason\":\"RISK\"}"));
        JsonNode p = f.adminGet("participants/1001");
        assertTrue(p.path("live").isNull());
        assertEquals("LOADING", p.path("liveReason").asText());
        assertEquals("NOT_CHECKED", f.adminGet("participants/1").path("liveReason").asText());
        assertEquals("1", one("SELECT count(*) FROM ledger_entry"));
    }
}
