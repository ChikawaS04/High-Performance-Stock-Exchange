package integration;

import com.fasterxml.jackson.databind.JsonNode;
import db.RequiresTestDatabase;
import db.TestDatabase;
import model.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static integration.ReporterHarness.await;
import static integration.StageVenue.*;
import static org.junit.jupiter.api.Assertions.*;

/** CREDO Demo's nightly reset and "Reset demo now" on a running venue (P24-7a-2, D3). */
@RequiresTestDatabase
class DemoResetVenueTest {

    private static final long DEMO = 2L;
    private static final long START_CASH = 1_000_000L * 10_000L;
    private static final long START_SHARES = 200L;

    @TempDir
    Path root;

    private StageVenue v;

    @AfterEach
    void stop() throws Exception {
        if (v != null) v.close();
    }

    private String wallet() {
        JsonNode live = v.live(DEMO);
        return live.path("cash").asLong() + " " + live.path("position").asLong() + " " + live.path("openOrders").asInt();
    }

    private static final String RESETS = "SELECT count(*) FROM admin_audit WHERE action = 'DEMO_RESET' AND outcome = 'OK'";

    private static String start() {
        return START_CASH + " " + START_SHARES + " 0";
    }

    private static String entries(String kind) {
        return TestDatabase.queryOne("SELECT coalesce(string_agg(business_date || ':' || cash_delta || ':' || quantity_delta,"
                + " ' ' ORDER BY entry_id), '') FROM ledger_entry WHERE kind = '" + kind + "'");
    }

    private void trade(StageVenue.Client demo, long house, long quantity) {
        long id = demo.rest(Side.BUY, PX, quantity, "");
        v.house(ReporterHarness.limit(house, Side.SELL, PX, quantity));
        await("the fill", () -> demo.filled(id) == quantity);
    }

    private JsonNode reset(int status, UUID id) {
        return v.admin(status, "demo/reset", "{\"requestId\":\"" + id + "\"}");
    }

    @Test
    void theDemoIsTheParticipantTheStageResets() throws Exception {
        TestDatabase.cleanAndMigrate();
        assertEquals(Long.toString(clearing.DemoReset.PARTICIPANT_ID),
                TestDatabase.queryOne("SELECT participant_id FROM participant WHERE is_demo"));
    }

    /** Three nights: the first fills an empty wallet, the second undoes a day's trading, the third has a restart in it. */
    @Test
    void everyNightItStartsAgainWithoutAMismatch() throws Exception {
        v = new StageVenue(root, true);
        assertEquals("0 0 0", wallet());
        v.close(DAY);
        v.awaitCleared(DAY);
        assertEquals(DAY + ":" + START_CASH + ":0 " + DAY + ":0:" + START_SHARES, entries("DEMO_RESET"));
        v.open(DAY + 1);
        await("the start values", () -> start().equals(wallet()));

        StageVenue.Client demo = v.demo();
        trade(demo, 1L, 50L);
        for (int i = 0; i < 40; i++) demo.rest(Side.SELL, PX + 1_000L + 100L * i, 1L, "");
        assertEquals(START_CASH - 50L * PX + " " + (START_SHARES + 50L) + " 40", wallet());
        v.stopReporter();   // so this date stays uncleared for now
        v.close(DAY + 1);
        v.open(DAY + 2);
        v.stageCaughtUp();
        assertEquals(List.of(), v.book(), "all 40 cancelled");
        assertEquals("ORDER_REJECTED DEMO_RESET", demo.first(demo.order(Side.BUY, PX, 1L)));
        assertEquals("409 DEMO_AWAITING_CLEARING", v.refusal("demo/reset", "{\"requestId\":\"" + UUID.randomUUID() + "\"}"));

        v.clock = java.time.Clock.offset(JournaledVenue.CLOCK, java.time.Duration.ofDays(2));
        v.restart();   // the refusal is rebuilt from the close above the last cleared one, then clearing catches up
        v.awaitCleared(DAY + 1);
        await("the start values", () -> start().equals(wallet()));
        StageVenue.Client again = v.demo();
        trade(again, 2L, 10L);
        v.close(DAY + 2);
        v.awaitCleared(DAY + 2);
        assertEquals(0, v.stage.clearingMismatches().count());
        assertEquals(START_CASH + " " + START_SHARES, TestDatabase.queryOne("SELECT b.cash || ' ' || p.quantity FROM"
                + " account_balance b JOIN account_position p USING (account_id, business_date) JOIN account a USING"
                + " (account_id) WHERE participant_id = 2 AND business_date = " + (DAY + 3)));
        String journal = TestDatabase.queryOne("SELECT count(*) FILTER (WHERE a.event_ts = c.closed_ts) || '/' || count(*) FROM"
                + " executions a JOIN clearing_run c USING (business_date) WHERE a.event_type = 'ORDER_CANCELLED'");
        assertEquals("40/40", journal, "stamped with their close");
    }

    @Test
    void resettingNowThenTheNightlyResetAgree() throws Exception {
        v = new StageVenue(root, true);
        UUID first = UUID.randomUUID();
        JsonNode r = reset(200, first);
        assertEquals(2, r.path("entries").size());
        assertEquals("CASH_DEPOSIT", r.path("entries").get(0).path("kind").asText());
        await("the start values", () -> start().equals(wallet()));
        StageVenue.Client demo = v.demo();
        await("it trades again", () -> "ORDER_ACCEPTED".equals(demo.first(demo.order(Side.BUY, PX - 5_000L, 1L))));
        trade(demo, 1L, 30L);
        long sold = demo.rest(Side.SELL, PX + 100L, 100L, "");
        v.house(ReporterHarness.limit(2L, Side.BUY, PX + 100L, 80L));
        await("the sale", () -> demo.filled(sold) == 80L);

        assertTrue(reset(200, first).path("repeated").asBoolean(), "the same request does nothing");
        assertTrue(v.live(DEMO).path("openOrders").asInt() > 0);
        r = reset(200, UUID.randomUUID());
        assertEquals("CASH_WITHDRAWAL SECURITIES_DEPOSIT", r.path("entries").get(0).path("kind").asText() + " "
                + r.path("entries").get(1).path("kind").asText());
        await("the start values", () -> start().equals(wallet()));
        v.caughtUp();
        assertTrue(v.book().stream().noneMatch(o -> o.startsWith("2/")));
        assertEquals("DEMO_RESET", TestDatabase.queryOne("SELECT action FROM admin_audit ORDER BY audit_id DESC LIMIT 1"));
        assertEquals("2", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry WHERE admin_audit_id ="
                + " (SELECT max(audit_id) FROM admin_audit)"), "both entries name the row");
        assertEquals("2", TestDatabase.queryOne(RESETS), "the repeated request wrote none");

        // Nothing traded since, so no entry is needed: its order is cancelled all the same, and there is a row.
        await("it trades again", () -> "ORDER_ACCEPTED".equals(demo.first(demo.order(Side.BUY, PX - 5_000L, 1L))));
        assertEquals(1, v.live(DEMO).path("openOrders").asInt());
        assertEquals(0, reset(200, UUID.randomUUID()).path("entries").size());
        v.caughtUp();
        assertTrue(v.book().stream().noneMatch(o -> o.startsWith("2/")));
        assertEquals("3", TestDatabase.queryOne(RESETS));
        String values = START_CASH + " " + START_SHARES;
        assertEquals("ADMIN 2 " + values + " " + values + " " + DAY + " 0", TestDatabase.queryOne("SELECT actor_kind || ' '"
                + " || participant_id || ' ' || (before_state->>'cash') || ' ' || (before_state->>'position') || ' ' ||"
                + " (after_state->>'cash') || ' ' || (after_state->>'position') || ' ' || (after_state->>'businessDate')"
                + " || ' ' || (SELECT count(*) FROM ledger_entry WHERE admin_audit_id = audit_id) FROM admin_audit"
                + " ORDER BY audit_id DESC LIMIT 1"));

        await("it trades again", () -> "ORDER_ACCEPTED".equals(demo.first(demo.order(Side.BUY, PX - 5_000L, 1L))));
        trade(demo, 3L, 7L);
        v.close(DAY);
        assertEquals("409 DEMO_AWAITING_CLEARING", v.refusal("demo/reset", "{\"requestId\":\"" + UUID.randomUUID() + "\"}"));
        v.awaitCleared(DAY);
        v.open(DAY + 1);
        await("the start values", () -> start().equals(wallet()));
        v.close(DAY + 1);
        v.awaitCleared(DAY + 1);
        assertEquals(0, v.stage.clearingMismatches().count());
        assertEquals(DAY + ":" + 7L * PX + ":0 " + DAY + ":0:-7", entries("DEMO_RESET"), "only what followed the reset");
    }

    /** Stopped partway or unanswered, either way: what was committed holds, the pause ends, and again is safe. */
    @Test
    void aResetWhoseCommitWasNotAnswered() throws Exception {
        v = new StageVenue(root, true);
        for (StageVenue.Lost how : StageVenue.Lost.values()) {
            v.lose = how;
            assertEquals("503 OUTCOME_UNKNOWN", v.refusal("demo/reset", "{\"requestId\":\"" + UUID.randomUUID() + "\"}"));
            String expected = how == StageVenue.Lost.AFTER ? start() : "0 0 0";
            await("the outcome", () -> expected.equals(wallet()));
            StageVenue.Client demo = v.demo();
            await("the end of the pause", () -> !demo.first(demo.order(Side.BUY, PX - 5_000L, 1L)).contains("DEMO_RESET"));
        }
        reset(200, UUID.randomUUID());
        await("the start values", () -> start().equals(wallet()));
        assertEquals("2", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry"));
    }

    /** F5. A clearing that failed for good leaves the demo refused, and only the demo, until a restart clears the date. */
    @Test
    void aFailedClearingKeepsTheDemoRefusedUntilARestart() throws Exception {
        v = new StageVenue(root, true);
        reset(200, UUID.randomUUID());
        await("the start values", () -> start().equals(wallet()));
        long firm = v.firm("Alpha", "a@alpha.test");
        v.deposit(firm, 100L * PX, 0L);
        StageVenue.Client a = v.session("a@alpha.test");
        StageVenue.Client demo = v.demo();
        await("it trades", () -> "ORDER_ACCEPTED".equals(demo.first(demo.order(Side.BUY, PX - 5_000L, 1L))));
        TestDatabase.execute("CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION"
                + " 'injected' USING ERRCODE = 'check_violation'; END $$");
        TestDatabase.execute("CREATE TRIGGER refuse BEFORE INSERT ON account_balance FOR EACH ROW EXECUTE FUNCTION refuse()");
        v.close(DAY);
        await("a failed clearing", () -> "FAILED".equals(v.clearing.state()));
        v.open(DAY + 1);
        a.rest(Side.BUY, PX - 5_000L, 1L, "");
        assertEquals("ORDER_REJECTED DEMO_RESET", demo.first(demo.order(Side.BUY, PX - 5_000L, 1L)));
        assertEquals("409 DEMO_AWAITING_CLEARING", v.refusal("demo/reset", "{\"requestId\":\"" + UUID.randomUUID() + "\"}"));
        TestDatabase.execute("DROP TRIGGER refuse ON account_balance");
        TestDatabase.execute("DROP FUNCTION refuse()");
        v.clock = java.time.Clock.offset(JournaledVenue.CLOCK, java.time.Duration.ofDays(1));
        v.restart();
        v.awaitCleared(DAY);
        StageVenue.Client again = v.demo();
        await("it trades again", () -> "ORDER_ACCEPTED".equals(again.first(again.order(Side.BUY, PX - 5_000L, 1L))));
        assertEquals(start().substring(0, start().lastIndexOf(' ')), wallet().substring(0, wallet().lastIndexOf(' ')));
        assertEquals(0, v.stage.clearingMismatches().count());
    }

    /** V14's refusal: the date closed while the reset ran. It is not dated again, and the nightly reset does it. */
    @Test
    void aDateThatClosesUnderAResetIsRefused() throws Exception {
        v = new StageVenue(root, true);
        v.staleWord = util.VenueStatus.sessionWord(true, DAY, 0);
        TestDatabase.execute("CREATE FUNCTION late() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION"
                + " 'closed' USING ERRCODE = 'check_violation'; END $$");
        TestDatabase.execute("CREATE TRIGGER a_late BEFORE INSERT ON ledger_entry FOR EACH ROW EXECUTE FUNCTION late()");
        assertEquals("409 SESSION_CHANGED", v.refusal("demo/reset", "{\"requestId\":\"" + UUID.randomUUID() + "\"}"));
        TestDatabase.execute("DROP TRIGGER a_late ON ledger_entry");
        TestDatabase.execute("DROP FUNCTION late()");
        v.staleWord = null;
        reset(200, UUID.randomUUID());
        await("the start values", () -> start().equals(wallet()));
    }

    /** Amendment c. Suspended: the nightly reset still fills the wallet, and neither reset lets it trade. */
    @Test
    void aSuspendedDemoIsResetAndStaysSuspended() throws Exception {
        v = new StageVenue(root, true);
        v.admin(200, "participants/2/suspend", "{\"reason\":\"OPERATIONS\"}");
        reset(200, UUID.randomUUID());
        await("the start values", () -> start().equals(wallet()));
        v.admin(200, "participants/2/reactivate", "{}");
        v.refresh();
        StageVenue.Client demo = v.demo();
        trade(demo, 1L, 5L);
        v.admin(200, "participants/2/suspend", "{\"reason\":\"OPERATIONS\"}");
        v.close(DAY);
        v.awaitCleared(DAY);
        v.open(DAY + 1);
        await("the start values", () -> start().equals(wallet()));
        assertEquals("SUSPENDED", TestDatabase.queryOne("SELECT status FROM participant WHERE participant_id = 2"));
        assertNull(v.demo());
        reset(200, UUID.randomUUID());
        assertTrue(v.read("/api/admin/participants/2").path("status").asText().equals("SUSPENDED"));
        assertEquals(0, v.stage.clearingMismatches().count());
    }

    /** With sign-in not enforced nothing of the demo's is written or cancelled, in the database or the journal. */
    @Test
    void withoutEnforcementNothingIsTouched() throws Exception {
        v = new StageVenue(root, true);
        reset(200, UUID.randomUUID());
        await("the start values", () -> start().equals(wallet()));
        StageVenue.Client demo = v.demo();
        await("it trades again", () -> "ORDER_ACCEPTED".equals(demo.first(demo.order(Side.BUY, PX - 5_000L, 1L))));
        v.caughtUp();
        v.stop();
        v.enforced = false;
        v.start();
        v.caughtUp();
        List<String> book = v.book();
        assertTrue(book.stream().anyMatch(o -> o.startsWith("2/")));
        long commands = v.venue.pipeline().journaledSeq();
        assertEquals("409 ENFORCEMENT_OFF", v.refusal("demo/reset", "{\"requestId\":\"" + UUID.randomUUID() + "\"}"));
        v.close(DAY);
        v.awaitCleared(DAY);
        v.open(DAY + 1);
        assertEquals(commands + 2L, v.venue.pipeline().journaledSeq(), "the close and the open, no cancel");
        v.caughtUp();
        assertEquals(book, v.book());
        assertEquals("2 0", TestDatabase.queryOne("SELECT count(*) || ' ' || count(*) FILTER (WHERE kind = 'DEMO_RESET')"
                + " FROM ledger_entry"));
    }
}
