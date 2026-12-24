package integration;

import com.fasterxml.jackson.databind.JsonNode;
import db.RequiresTestDatabase;
import db.TestDatabase;
import model.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import risk.StageFaults;

import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static integration.ReporterHarness.await;
import static integration.StageVenue.*;
import static org.junit.jupiter.api.Assertions.*;

/** Suspending, reactivating and closing a participant of a running venue, over HTTP (P24-7a-2). */
@RequiresTestDatabase
class SuspensionVenueTest {

    private static final String REASON = "{\"reason\":\"RISK\"}";

    @TempDir
    Path root;

    private StageVenue v;

    @AfterEach
    void stop() throws Exception {
        if (v != null) v.close();
    }

    private static String suspend(long firm) {
        return "participants/" + firm + "/suspend";
    }

    @Test
    void aSuspensionCancelsEverythingClosesItsChannelsAndReplaysToTheSameBook() throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        long other = v.firm("Beta", "b@beta.test");
        long bot = v.trader(firm, "t@alpha.test", "TRADER");
        v.deposit(firm, 100_000L * PX, 10_000L);
        v.deposit(other, 100_000L * PX, 10_000L);
        StageVenue.Client a = v.session("a@alpha.test");
        StageVenue.Client k = v.key(firm, bot);
        StageVenue.Client b = v.session("b@beta.test");
        a.rest(Side.BUY, PX - 200L, 10L, "");
        a.rest(Side.SELL, PX + 500L, 500L, ",\"maxFloor\":50");
        long partly = k.rest(Side.SELL, PX + 100L, 100L, "");
        k.rest(Side.BUY, -1L, 5L, ",\"ordType\":\"PEG_MID\"");
        b.rest(Side.BUY, PX - 100L, 7L, "");
        assertEquals("ORDER_FILLED", b.first(b.order(Side.BUY, PX + 100L, 30L)));
        await("the partial fill", () -> k.filled(partly) == 30L);
        v.caughtUp();
        assertEquals(4, v.live(firm).path("openOrders").asInt());

        JsonNode done = v.admin(200, suspend(firm), REASON);
        assertEquals("SUSPENDED 4 false", done.path("status").asText() + " " + done.path("ordersCancelled").asInt() + " "
                + done.path("repeated").asBoolean());
        assertEquals(4401, a.awaitClosed());
        assertEquals(4401, k.awaitClosed());
        v.caughtUp();
        assertEquals(1, v.book().size(), v.book()::toString);
        assertTrue(v.book().get(0).startsWith(other + "/"));
        JsonNode live = v.live(firm);
        assertEquals(0, live.path("openOrders").asInt());
        assertEquals(live.path("cash").asLong(), live.path("buyingPower").asLong(), "nothing is reserved any more");
        assertEquals("PARTICIPANT_SUSPENDED {\"reason\": \"RISK\", \"status\": \"SUSPENDED\"}", TestDatabase.queryOne(
                "SELECT action || ' ' || after_state FROM admin_audit ORDER BY audit_id DESC LIMIT 1"));
        assertEquals("4", TestDatabase.queryOne("SELECT count(*) FROM executions WHERE event_type = 'ORDER_CANCELLED'"
                + " AND order_inbound_seq IN (SELECT inbound_seq FROM orders WHERE participant_id = " + firm + ")"));
        assertThrows(AssertionError.class, () -> v.session("a@alpha.test"));

        long version = version(firm);
        assertEquals("0 true", again(firm));
        assertEquals("PARTICIPANT_HALT_REPEATED OK {\"status\": \"SUSPENDED\"} {\"reason\": \"OTHER\", \"status\": \"SUSPENDED\"}",
                TestDatabase.queryOne("SELECT action || ' ' || outcome || ' ' || before_state || ' ' || after_state"
                        + " FROM admin_audit WHERE participant_id = " + firm + " ORDER BY audit_id DESC LIMIT 1"));
        assertEquals("1", TestDatabase.queryOne("SELECT count(*) FROM admin_audit WHERE action = 'PARTICIPANT_SUSPENDED'"));
        assertEquals(version, version(firm), "the repeated halt is not a change of status");
        for (String bad : List.of("{}", "{\"reason\":\"because\"}", "{\"reason\":\"RISK\",\"note\":\"x\"}")) {
            assertEquals(400, v.admin(suspend(firm), bad).statusCode(), bad);
        }
        assertEquals("409 NOT_ALLOWED", v.refusal(suspend(1L), REASON), "the house");
        assertEquals("404 NOT_FOUND", v.refusal(suspend(999L), REASON));

        List<String> book = v.book();
        v.restart();
        v.caughtUp();
        assertEquals(book, v.book(), "the replay");
        assertEquals("SENT", v.stage.startHalts());

        v.admin(200, "participants/" + firm + "/reactivate", "{}");
        assertEquals("409 NOT_SUSPENDED", v.refusal("participants/" + firm + "/reactivate", "{}"));
        v.refresh();
        StageVenue.Client back = v.session("a@alpha.test");
        back.rest(Side.BUY, PX - 300L, 1L, "");
        v.caughtUp();
        assertEquals(2, v.book().size());
    }

    /** The version the loader reads for the participant's status. */
    private static long version(long firm) throws Exception {
        try (java.sql.Connection c = TestDatabase.database().connect()) {
            return risk.RiskDesk.statusVersion(c, firm);
        }
    }

    private String again(long firm) {
        JsonNode r = v.admin(200, suspend(firm), "{\"reason\":\"OTHER\"}");
        return r.path("ordersCancelled").asInt() + " " + r.path("repeated").asBoolean();
    }

    /**
     * F2. The process stopped after the commit and before the cancels: the next start cancels what the participant left
     * before anything can trade with it, whether or not sign-in is enforced.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStopAfterTheCommitLeavesNothingToTradeWithAtTheNextStart(boolean enforcedAtRestart) throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        v.deposit(firm, 100_000L * PX, 10_000L);
        StageVenue.Client a = v.session("a@alpha.test");
        for (int i = 0; i < 50; i++) a.rest(Side.SELL, PX + 100L * i, 10L, "");
        v.stop();
        suspendInTheDatabaseOnly(firm);

        StageVenue next = v = againOn(v, enforcedAtRestart);   // returns once the port is bound
        next.house(ReporterHarness.limit(1L, Side.BUY, PX + 10_000L, 100L));
        next.caughtUp();
        assertEquals(List.of("1/1 BUY " + (PX + 10_000L) + " 100"), next.book(), "nobody was there to sell");
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM executions WHERE trade_id IS NOT NULL"));
        assertEquals("50", TestDatabase.queryOne("SELECT count(*) FROM executions WHERE event_type = 'ORDER_CANCELLED'"));
        JsonNode risk = next.json(next.send(next.request("/health").GET()).body()).path("risk");
        assertEquals("SENT", risk.path("startHalts").asText());
        assertEquals(enforcedAtRestart ? "READY" : "OFF", risk.path("state").asText());
    }

    private static void suspendInTheDatabaseOnly(long firm) {
        TestDatabase.transaction("UPDATE participant SET status = 'SUSPENDED' WHERE participant_id = " + firm,
                "INSERT INTO admin_audit (ts, actor_kind, action, participant_id) VALUES (1, 'SYSTEM', 'PARTICIPANT_SUSPENDED', "
                        + firm + ")");
    }

    /** {@code v}'s data under a venue with or without sign-in enforced. */
    private static StageVenue againOn(StageVenue v, boolean enforced) throws Exception {
        v.enforced = enforced;
        v.start();
        return v;
    }

    /** With sign-in not enforced a suspension reaches the stage all the same. */
    @Test
    void aSuspensionWorksWithSignInNotEnforced() throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        v.deposit(firm, 0L, 100L);
        v.session("a@alpha.test").rest(Side.SELL, PX, 10L, "");
        v.stop();
        againOn(v, false);
        v.house(ReporterHarness.limit(1L, Side.BUY, PX - 500L, 1L));
        v.caughtUp();
        assertEquals(2, v.book().size());
        assertEquals("ENFORCEMENT_OFF", v.read("/api/admin/participants/" + firm).path("liveReason").asText());
        assertEquals(1, v.admin(200, suspend(firm), REASON).path("ordersCancelled").asInt());
        v.caughtUp();
        assertEquals(List.of("1/1 BUY " + (PX - 500L) + " 1"), v.book());
    }

    /** Between a close and the next open, and with the demo as an off switch (amendment c). */
    @Test
    void whileTheSessionIsClosedAndForTheDemo() throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        v.deposit(firm, 100L * PX, 0L);
        v.session("a@alpha.test").rest(Side.BUY, PX, 10L, "");
        v.close(DAY);
        assertEquals(1, v.admin(200, suspend(firm), REASON).path("ordersCancelled").asInt());
        v.caughtUp();
        assertEquals(List.of(), v.book());
        v.awaitCleared(DAY);
        v.open(DAY + 1);

        assertNotNull(v.demo());
        v.admin(200, suspend(2L), REASON);
        assertNull(v.demo(), "no session while it is suspended");
        assertEquals("409 NOT_ALLOWED", v.refusal("participants/2/close", REASON));
        v.admin(200, "participants/2/reactivate", "{}");
        assertNotNull(v.demo());
    }

    /** A commit whose answer was lost, either way it went: the stage ends up as the database is. */
    @ParameterizedTest
    @ValueSource(strings = {"BEFORE", "AFTER"})
    void anUnknownCommitEndsAsTheDatabaseSays(String how) throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        v.deposit(firm, 100L * PX, 0L);
        StageVenue.Client a = v.session("a@alpha.test");
        a.rest(Side.BUY, PX, 10L, "");
        v.lose = StageVenue.Lost.valueOf(how);
        assertEquals("503 OUTCOME_UNKNOWN", v.refusal(suspend(firm), REASON));
        if (how.equals("AFTER")) {
            await("the cancel", () -> v.live(firm).path("openOrders").asInt() == 0);
            v.caughtUp();
            assertEquals(List.of(), v.book());
            assertEquals(4401, a.awaitClosed());
        } else {
            v.refresh();
            a.rest(Side.BUY, PX - 100L, 1L, "");
            v.caughtUp();
            assertEquals(2, v.book().size());
        }
    }

    /** Suspends and reactivates at once, many times: the stage always ends as the database is. */
    @Test
    void suspendingAndReactivatingAtOnceEndAsTheDatabaseIs() throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        int suspended = 0;
        for (int i = 0; i < 30; i++) {
            CompletableFuture<HttpResponse<String>> one = CompletableFuture.supplyAsync(() -> v.admin(suspend(firm), REASON));
            CompletableFuture<HttpResponse<String>> two = CompletableFuture.supplyAsync(() ->
                    v.admin("participants/" + firm + "/reactivate", "{}"));
            CompletableFuture<Void> read = CompletableFuture.runAsync(v.loader::refresh);
            assertEquals(200, one.join().statusCode(), () -> one.join().body());
            assertTrue(List.of(200, 409).contains(two.join().statusCode()), () -> two.join().body());
            read.join();
            v.refresh();
            boolean inDatabase = "SUSPENDED".equals(TestDatabase.queryOne("SELECT status FROM participant WHERE participant_id = " + firm));
            assertEquals(inDatabase, StageFaults.halted(v.stage, firm), "round " + i);
            if (inDatabase) suspended++;
        }
        System.out.println("SuspensionVenueTest: 30 races, " + suspended + " ended suspended");
    }

    /** Amendment e. The stage fails on a request before it changed anything: 500, and the venue trades on. */
    @Test
    void aRequestTheStageFailsOnIsA500AndTheVenueGoesOn() throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        long other = v.firm("Beta", "b@beta.test");
        v.deposit(firm, 100L * PX, 0L);
        v.deposit(other, 100L * PX, 0L);
        StageVenue.Client a = v.session("a@alpha.test");
        StageVenue.Client b = v.session("b@beta.test");
        a.rest(Side.BUY, PX, 1L, "");
        StageFaults.early(v.stage);
        assertEquals(500, v.admin(ledger(firm), money("CASH_WITHDRAWAL", UUID.randomUUID(), PX)).statusCode());
        assertEquals(500, v.admin(suspend(firm), REASON).statusCode());
        assertEquals("SUSPENDED 0", TestDatabase.queryOne("SELECT status || ' ' || (SELECT count(*) FROM ledger_entry WHERE"
                + " kind LIKE '%WITHDRAWAL') FROM participant WHERE participant_id = " + firm), "the one committed, the other not");
        b.rest(Side.BUY, PX - 100L, 1L, "");
        StageFaults.none(v.stage);
        await("the halt that was committed", () -> StageFaults.halted(v.stage, firm));
        v.caughtUp();
        assertEquals(1, v.book().size());
        assertTrue(v.venue.pipeline().running());
    }

    // ------------------------------------------------------------------ closing

    private String left(long firm) {
        JsonNode r = v.admin(409, "participants/" + firm + "/close", REASON);
        return r.path("error").asText() + r.path("values");
    }

    @Test
    void closingWaitsUntilNothingIsLeft() throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        long bot = v.trader(firm, "t@alpha.test", "TRADER");
        v.key(firm, bot);
        assertEquals("409 NOT_SUSPENDED", v.refusal("participants/" + firm + "/close", REASON));
        v.deposit(firm, 10L * PX, 5L);
        v.admin(200, suspend(firm), REASON);
        assertEquals("NOT_ZERO[\"cash\",\"position\"]", left(firm));
        v.admin(201, ledger(firm), money("CASH_WITHDRAWAL", UUID.randomUUID(), 10L * PX));
        v.refresh();
        assertEquals("NOT_ZERO[\"position\"]", left(firm));
        v.admin(201, ledger(firm), shares("SECURITIES_WITHDRAWAL", UUID.randomUUID(), 5L));
        v.refresh();

        // A deposit for the next date is not in the stage yet; the database has it.
        v.staleWord = util.VenueStatus.sessionWord(false, 0, DAY);
        v.admin(201, ledger(firm), money("CASH_DEPOSIT", UUID.randomUUID(), 1L));
        v.staleWord = null;
        assertEquals("NOT_ZERO[\"cash\"]", left(firm));
        v.close(DAY);
        v.awaitCleared(DAY);
        v.open(DAY + 1);
        v.refresh();
        v.admin(201, ledger(firm), money("CASH_WITHDRAWAL", UUID.randomUUID(), 1L));
        v.refresh();

        v.stopReporter();
        v.house(ReporterHarness.limit(1L, Side.BUY, PX, 1L));   // an event the database lacks
        v.stageCaughtUp();
        assertEquals("409 LIVE_VALUES_UNAVAILABLE", v.refusal("participants/" + firm + "/close", REASON));
        v.startReporter();
        v.caughtUp();
        JsonNode closed = v.admin(200, "participants/" + firm + "/close", "{\"reason\":\"REQUESTED\"}");
        assertEquals("CLOSED 2 1", closed.path("status").asText() + " " + closed.path("tradersDisabled").asInt() + " "
                + closed.path("keysRevoked").asInt());
        assertEquals("409 NOT_SUSPENDED", v.refusal("participants/" + firm + "/reactivate", "{}"));
        assertEquals("409 NOT_ACTIVE", v.refusal(suspend(firm), REASON));
        assertEquals("409 PARTICIPANT_CLOSED", v.refusal(ledger(firm), money("CASH_WITHDRAWAL", UUID.randomUUID(), 1L)));
        assertEquals("0 2", TestDatabase.queryOne("SELECT (SELECT count(*) FROM api_key WHERE revoked_ts IS NULL) || ' ' ||"
                + " (SELECT count(*) FROM trader WHERE status = 'DISABLED')"));
    }

    /** An order the stage still holds, and one database that has no fill the stage saw, with sign-in not enforced. */
    @Test
    void closingIsRefusedForAnOpenOrder() throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        v.deposit(firm, 0L, 1L);
        v.session("a@alpha.test").rest(Side.SELL, PX, 1L, "");
        // Suspended without telling the stage, so the order is still there.
        suspendInTheDatabaseOnly(firm);
        JsonNode r = v.admin(409, "participants/" + firm + "/close", REASON);
        assertTrue(r.path("values").toString().contains("position"), r::toString);
        TestDatabase.execute("UPDATE participant SET status = 'ACTIVE' WHERE participant_id = " + firm);
        v.stop();
        againOn(v, false);
        suspendInTheDatabaseOnly(firm);
        assertEquals("NOT_ZERO[\"openOrders\"]", left(firm));
        v.admin(200, suspend(firm), REASON);
        v.caughtUp();
        assertEquals("NOT_ZERO[\"position\"]", left(firm), "from the database");
        v.admin(201, ledger(firm), shares("SECURITIES_WITHDRAWAL", UUID.randomUUID(), 1L));
        v.admin(200, "participants/" + firm + "/close", REASON);
    }
}
