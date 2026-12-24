package integration;

import com.fasterxml.jackson.databind.JsonNode;
import db.RequiresTestDatabase;
import db.TestDatabase;
import model.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;

import static integration.ReporterHarness.await;
import static integration.StageVenue.*;
import static org.junit.jupiter.api.Assertions.*;

/** Withdrawals from a running venue, over HTTP (P24-7a-2). */
@RequiresTestDatabase
class WithdrawalVenueTest {

    @TempDir
    Path root;

    private StageVenue v;
    private long firm;
    private StageVenue.Client a;

    @BeforeEach
    void start() throws Exception {
        v = new StageVenue(root, true);
        firm = v.firm("Alpha", "a@alpha.test");
        v.deposit(firm, 100L * PX, 100L);
        a = v.session("a@alpha.test");
    }

    @AfterEach
    void stop() throws Exception {
        if (v != null) v.close();
    }

    private static String cash(UUID id, long shares) {
        return money("CASH_WITHDRAWAL", id, shares * PX);
    }

    private static String entries() {
        return TestDatabase.queryOne("SELECT count(*) FROM ledger_entry WHERE kind LIKE '%WITHDRAWAL'");
    }

    private long held() {
        return v.live(firm).path("heldCash").asLong();
    }

    @Test
    void whatIsFreeCanBeTakenOutOnce() {
        a.rest(Side.BUY, PX, 40L, "");
        a.rest(Side.SELL, PX + 100L, 30L, "");
        assertEquals("409 INSUFFICIENT_BUYING_POWER", v.refusal(ledger(firm), cash(UUID.randomUUID(), 61L)));
        assertEquals("409 INSUFFICIENT_POSITION", v.refusal(ledger(firm),
                shares("SECURITIES_WITHDRAWAL", UUID.randomUUID(), 71L)));
        assertEquals("LEDGER_WITHDRAWAL REFUSED INSUFFICIENT_POSITION", TestDatabase.queryOne("SELECT action || ' ' || outcome"
                + " || ' ' || reason FROM admin_audit ORDER BY audit_id DESC LIMIT 1"));
        UUID id = UUID.randomUUID();
        JsonNode made = v.admin(201, ledger(firm), cash(id, 60L));
        assertEquals(-60L * PX, made.path("cashDelta").asLong());
        assertEquals("ORDER_REJECTED BUYING_POWER", a.first(a.order(Side.BUY, PX, 1L)), "at once, before the loader");
        JsonNode same = v.admin(200, ledger(firm), cash(id, 60L));
        assertTrue(same.path("repeated").asBoolean());
        assertEquals(made.path("entryId"), same.path("entryId"));
        assertEquals("409 REQUEST_ID_REUSED", v.refusal(ledger(firm), cash(id, 59L)));
        v.admin(201, ledger(firm), shares("SECURITIES_WITHDRAWAL", UUID.randomUUID(), 70L));
        v.refresh();
        JsonNode live = v.live(firm);
        assertEquals("400000 0 30 0 0", live.path("cash").asLong() / 100L + " " + live.path("buyingPower").asLong() + " "
                + live.path("position").asLong() + " " + live.path("heldCash").asLong() + " " + live.path("heldQuantity").asLong());
        assertEquals("2", entries());
        assertEquals("LEDGER_WITHDRAWAL", TestDatabase.queryOne("SELECT action FROM admin_audit ORDER BY audit_id DESC LIMIT 1"));
        assertEquals("409 NOT_ALLOWED", v.refusal(ledger(2L), cash(UUID.randomUUID(), 1L)));
        assertEquals("409 NOT_ALLOWED", v.refusal(ledger(1L), cash(UUID.randomUUID(), 1L)));
        assertEquals(400, v.admin(ledger(firm), money("CASH_WITHDRAWAL", UUID.randomUUID(), -5L)).statusCode());
    }

    /** Amendment d. Whichever way it went, one hold and then the truth; the same request again never holds twice. */
    @Test
    void aCommitThatWasNotAnsweredKeepsOneHoldUntilTheTruthIsKnown() throws Exception {
        UUID lost = UUID.randomUUID();
        UUID made = UUID.randomUUID();
        try (Connection c = TestDatabase.database().connect(); Statement s = c.createStatement()) {
            for (UUID id : new UUID[]{lost, made}) {
                v.lose = id == lost ? StageVenue.Lost.BEFORE : StageVenue.Lost.AFTER;
                assertEquals("503 OUTCOME_UNKNOWN", v.refusal(ledger(firm), cash(id, 30L)));
            }
            await("the lost one given back and the made one applied", () -> {
                JsonNode live = v.live(firm);
                return live.path("cash").asLong() == 70L * PX && live.path("heldCash").asLong() == 0L;
            });

            // The outcome is unknown and the row is locked, so nobody can settle it yet.
            UUID open = UUID.randomUUID();
            v.lose = StageVenue.Lost.BEFORE;
            assertEquals("503 OUTCOME_UNKNOWN", v.refusal(ledger(firm), cash(open, 30L)));
            c.setAutoCommit(false);
            s.execute("SELECT 1 FROM participant WHERE participant_id = " + firm + " FOR UPDATE");
            assertTrue(held() == 30L * PX || held() == 0L);
            c.commit();
            assertEquals("201", Integer.toString(v.admin(ledger(firm), cash(open, 30L)).statusCode()));
            assertTrue(held() <= 30L * PX, "never two");
        }
        v.refresh();
        JsonNode live = v.live(firm);
        assertEquals(40L * PX, live.path("cash").asLong());
        assertEquals(0L, live.path("heldCash").asLong());
        assertEquals("2", entries());
        assertEquals("409 REQUEST_ID_REUSED", v.refusal(ledger(firm), cash(made, 31L)));
    }

    /**
     * Amendment g. Clearing holds the ledger for longer than an action waits: 503, nothing written, nothing held, and
     * the same request succeeds afterwards.
     */
    @Test
    void aLedgerLockedByClearingIsBusyAndTheSameRequestSucceedsAfterwards() throws Exception {
        UUID out = UUID.randomUUID();
        UUID in = UUID.randomUUID();
        try (Connection c = TestDatabase.database().connect(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("LOCK TABLE ledger_entry IN SHARE ROW EXCLUSIVE MODE");   // as ClearingStore takes it
            assertEquals("503 BUSY", v.refusal(ledger(firm), cash(out, 10L)));
            assertEquals("503 BUSY", v.refusal(ledger(firm), money("CASH_DEPOSIT", in, 5L * PX)));
            assertEquals("ORDER_ACCEPTED", a.first(a.order(Side.BUY, PX, 100L)), "trading and the freed hold");
            c.rollback();
        }
        assertEquals("0", entries());
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM admin_audit WHERE action LIKE 'LEDGER%'"
                + " AND outcome = 'OK' AND ts > (SELECT max(created_ts) FROM ledger_entry)"));
        assertEquals("409 INSUFFICIENT_BUYING_POWER", v.refusal(ledger(firm), cash(out, 10L)), "all of it is bid now");
        v.admin(201, ledger(firm), money("CASH_DEPOSIT", in, 5L * PX));
        v.refresh();
        v.admin(201, ledger(firm), cash(out, 5L));
    }

    /** F3. Dated to the next day, it is held from the close on, over a restart, and until that day opens. */
    @Test
    void aWithdrawalAfterTheCloseCannotBeSpentTwice() throws Exception {
        v.close(DAY);
        v.caughtUp();
        assertEquals(DAY + 1, v.admin(201, ledger(firm), cash(UUID.randomUUID(), 90L)).path("businessDate").asInt());
        v.refresh();
        assertEquals(90L * PX, held());
        v.stop();
        v.start();
        v.refresh();
        assertEquals(90L * PX, held(), "from the database");
        assertEquals("409 INSUFFICIENT_BUYING_POWER", v.refusal(ledger(firm), cash(UUID.randomUUID(), 11L)));
        v.awaitCleared(DAY);
        v.open(DAY + 1);
        v.refresh();
        JsonNode live = v.live(firm);
        assertEquals("10 0", live.path("cash").asLong() / PX + " " + live.path("heldCash").asLong());
        v.close(DAY + 1);
        v.awaitCleared(DAY + 1);
        assertEquals(0, v.stage.clearingMismatches().count());
    }

    /** Withdrawals while clearing runs on several dates: each in the opening its date leads to, and never a mismatch. */
    @Test
    void withdrawalsRacingClearingAreCarriedForward() throws Exception {
        int made = 0;
        for (int day = DAY; day < DAY + 5; day++) {
            v.close(day);
            for (int i = 0; i < 4; i++) {
                v.admin(201, ledger(firm), cash(UUID.randomUUID(), 1L));
                made++;
            }
            v.awaitCleared(day);
            v.open(day + 1);
        }
        v.refresh();
        assertEquals((100L - made) * PX, v.live(firm).path("cash").asLong());
        v.close(DAY + 5);
        v.awaitCleared(DAY + 5);
        assertEquals(Long.toString((100L - made) * PX), TestDatabase.queryOne("SELECT cash FROM account_balance b JOIN"
                + " account a USING (account_id) WHERE participant_id = " + firm + " ORDER BY business_date DESC LIMIT 1"));
        assertEquals(0, v.stage.clearingMismatches().count());
    }

    /** With sign-in not enforced the database decides, today's fills included, and only when the Reporter is there. */
    @Test
    void withoutEnforcementTheDatabaseDecides() throws Exception {
        long id = a.rest(Side.BUY, PX, 20L, "");
        v.house(ReporterHarness.limit(1L, Side.SELL, PX, 20L));
        await("the fill", () -> a.filled(id) == 20L);
        a.rest(Side.SELL, PX + 100L, 5L, "");
        v.caughtUp();
        v.stop();
        v.enforced = false;
        v.start();
        v.caughtUp();
        assertEquals("409 LIVE_VALUES_UNAVAILABLE", v.refusal(ledger(firm), cash(UUID.randomUUID(), 1L)), "an open order");
        v.house(ReporterHarness.limit(2L, Side.BUY, PX + 100L, 5L));
        v.caughtUp();
        assertEquals("409 INSUFFICIENT_BUYING_POWER", v.refusal(ledger(firm), money("CASH_WITHDRAWAL", UUID.randomUUID(),
                80L * PX + 5L * (PX + 100L) + 1L)));
        v.admin(201, ledger(firm), money("CASH_WITHDRAWAL", UUID.randomUUID(), 80L * PX + 5L * (PX + 100L)));
        assertEquals("409 INSUFFICIENT_POSITION", v.refusal(ledger(firm),
                shares("SECURITIES_WITHDRAWAL", UUID.randomUUID(), 116L)));
        v.stopReporter();
        v.house(ReporterHarness.limit(3L, Side.BUY, PX, 1L));
        v.stageCaughtUp();
        assertEquals("409 LIVE_VALUES_UNAVAILABLE", v.refusal(ledger(firm),
                shares("SECURITIES_WITHDRAWAL", UUID.randomUUID(), 115L)));
        v.startReporter();
        v.caughtUp();
        v.admin(201, ledger(firm), shares("SECURITIES_WITHDRAWAL", UUID.randomUUID(), 115L));
    }
}
