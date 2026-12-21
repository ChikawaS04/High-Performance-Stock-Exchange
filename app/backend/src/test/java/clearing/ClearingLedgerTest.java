package clearing;

import db.Database;
import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import util.ReporterStatus;
import util.VenueStatus;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static clearing.ClearingSeed.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Clearing on the ledger (P24-6, V14): one CLEARING entry per external account and symbol, every account rolled
 * forward by the date's entries, the ledger locked first so no entry of the date is missed, and a run that cannot
 * take the lock backing off and retrying.
 */
@RequiresTestDatabase
class ClearingLedgerTest {

    private static final int DAY = 20261106;        // no calendar row, so the next business date is the 7th
    private static final int NEXT = 20261107;
    private static final long PX = 1_000_000L;
    private static final long MID = 1_000_050L;
    private static final long AWAIT_MS = 15_000L;

    private final ClearingSeed seed = new ClearingSeed();
    private final AtomicLong wallClock = new AtomicLong(1_000L);
    private Clearing clearing;

    @BeforeEach
    void emptySchema() {
        TestDatabase.cleanAndMigrate();
        TestDatabase.execute("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'SYSTEM', 'TEST')");
    }

    @AfterEach
    void stop() {
        if (clearing != null) assertTrue(clearing.stop());
    }

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.currentTimeMillis() + AWAIT_MS;
        while (!done.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for " + what);
            LockSupport.parkNanos(1_000_000L);
        }
    }

    private ClearingStore.Attempt clear(int date, long lockTimeoutMs) throws SQLException {
        try (Connection connection = TestDatabase.database().connect()) {
            connection.setAutoCommit(false);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            return ClearingStore.clear(connection, date, () -> wallClock.addAndGet(10L), lockTimeoutMs);
        }
    }

    private ClearingStore.Attempt clear(int date) throws SQLException {
        return clear(date, ClearingStore.DEFAULT_LEDGER_LOCK_TIMEOUT_MS);
    }

    private static String entry(long participant, int date, String kind, long cash, String symbol, long quantity) {
        return "INSERT INTO ledger_entry (account_id, business_date, kind, cash_delta, symbol, quantity_delta,"
                + " admin_audit_id, created_ts) VALUES (" + account(participant) + ", " + date + ", '" + kind + "', " + cash
                + ", " + (symbol == null ? "NULL" : "'" + symbol + "'") + ", " + quantity + ", 1, 1)";
    }

    /**
     * A day of two brokers and the house, with an admin entry for each broker, still open: V14 refuses an admin entry
     * into a date once its run exists, so entries come before {@link #close()}.
     */
    private void trade() {
        seed.brokers();
        seed.fill(DAY, PX, 10L, "BUY", BROKER_A, BROKER_B);       // A buys 10 at $100.00 from B
        seed.fill(DAY, MID, 4L, "SELL", BROKER_A, HOUSE);         // A sells 4 at $100.005 to the house
        seed.fill(DAY, PX, 3L, "BUY", HOUSE, BROKER_B);           // the house buys 3 at $100.00 from B
        seed.fill(DAY, PX, 5L, "BUY", HOUSE, HOUSE);              // the house trades with itself
        balance(BROKER_A, DAY, 50_000_000L);
        position(BROKER_A, DAY, "ASML", 2L);
        balance(BROKER_B, DAY, 1_000L);
        position(BROKER_B, DAY, "ASML", 20L);
        TestDatabase.execute(entry(BROKER_A, DAY, "CASH_DEPOSIT", 7_000_000L, null, 0L));
        TestDatabase.execute(entry(BROKER_B, DAY, "SECURITIES_WITHDRAWAL", 0L, "ASML", -4L));
    }

    /** The close, recorded and caught up. */
    private void close() {
        seed.close(DAY);
        seed.caughtUp();
    }

    private void day() {
        trade();
        close();
    }

    /** Each external account's fills of {@code date}, summed from the executions: "cash quantity". */
    private static String fromExecutions(long participant, int date) {
        return TestDatabase.queryOne("SELECT coalesce(sum(CASE WHEN buys THEN -price * filled_quantity ELSE price *"
                + " filled_quantity END), 0) || ' ' || coalesce(sum(CASE WHEN buys THEN filled_quantity ELSE"
                + " -filled_quantity END), 0) FROM (SELECT price, filled_quantity, aggressor_side = 'BUY' AS buys FROM"
                + " executions WHERE event_type = 'ORDER_FILLED' AND business_date = " + date + " AND"
                + " aggressor_participant_id = " + participant + " UNION ALL SELECT price, filled_quantity, aggressor_side"
                + " = 'SELL' FROM executions WHERE event_type = 'ORDER_FILLED' AND business_date = " + date + " AND"
                + " passive_participant_id = " + participant + ") f");
    }

    private static String clearingEntry(long participant, int date) {
        return TestDatabase.queryOne("SELECT cash_delta || ' ' || quantity_delta FROM ledger_entry WHERE kind = 'CLEARING'"
                + " AND account_id = " + account(participant) + " AND business_date = " + date);
    }

    @Test
    void theClearingEntriesAreTheExecutionsAndEachIsCountedOnce() throws SQLException {
        day();
        assertEquals(ClearingStore.Kind.COMPLETED, clear(DAY).kind());

        for (long broker : new long[]{BROKER_A, BROKER_B}) {
            assertEquals(fromExecutions(broker, DAY), clearingEntry(broker, DAY), "broker " + broker);
        }
        assertEquals(List.of(account(BROKER_A) + " " + DAY + " " + DAY + " ASML", account(BROKER_B) + " " + DAY + " " + DAY
                        + " ASML"), rows("SELECT account_id, business_date, clearing_date, symbol FROM ledger_entry WHERE kind"
                        + " = 'CLEARING' ORDER BY account_id"));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry e JOIN account a USING (account_id)"
                + " WHERE e.kind = 'CLEARING' AND a.participant_id = " + DEMO), "an account that did not trade has none");
        assertEquals(TestDatabase.queryOne("SELECT -sum(cash_obligation) FROM clearing_obligation WHERE participant_id <> "
                + HOUSE), TestDatabase.queryOne("SELECT sum(cash_delta) FROM ledger_entry WHERE kind = 'CLEARING'"));

        // Opening plus every entry of the date, and nothing else: no obligation is added a second time.
        for (long broker : new long[]{BROKER_A, BROKER_B}) {
            assertEquals(TestDatabase.queryOne("SELECT b.cash + (SELECT sum(cash_delta) FROM ledger_entry WHERE account_id"
                            + " = b.account_id AND business_date = " + DAY + ") FROM account_balance b WHERE b.account_id = "
                            + account(broker) + " AND b.business_date = " + DAY),
                    TestDatabase.queryOne("SELECT cash FROM account_balance WHERE account_id = " + account(broker)
                            + " AND business_date = " + NEXT), "broker " + broker + "'s cash");
            assertEquals(TestDatabase.queryOne("SELECT p.quantity + (SELECT sum(quantity_delta) FROM ledger_entry WHERE"
                            + " account_id = p.account_id AND business_date = " + DAY + " AND symbol = 'ASML') FROM"
                            + " account_position p WHERE p.account_id = " + account(broker) + " AND p.business_date = " + DAY),
                    TestDatabase.queryOne("SELECT quantity FROM account_position WHERE account_id = " + account(broker)
                            + " AND business_date = " + NEXT), "broker " + broker + "'s position");
        }
        assertEquals(List.of(account(DEMO) + " " + NEXT + " 0",
                        account(BROKER_A) + " " + NEXT + " " + (50_000_000L + 7_000_000L - 5_999_800L),
                        account(BROKER_B) + " " + NEXT + " " + (1_000L + 13_000_000L)),
                rows("SELECT * FROM account_balance WHERE business_date = " + NEXT + " ORDER BY account_id"));
        assertEquals(List.of(account(BROKER_A) + " " + NEXT + " ASML 8", account(BROKER_B) + " " + NEXT + " ASML 3"),
                rows("SELECT * FROM account_position WHERE business_date = " + NEXT + " ORDER BY account_id"));
        assertEquals(List.of(NEXT + " ASML 7"), rows("SELECT * FROM house_position WHERE business_date = " + NEXT),
                "the house still rolls forward from its obligations");
    }

    @Test
    void aSecondRunChangesNothingAndNoEntryCanBeDatedIntoTheClearedDate() throws SQLException {
        day();
        assertEquals(ClearingStore.Kind.COMPLETED, clear(DAY).kind());
        List<String> before = dump();
        List<String> ledger = rows("SELECT xmin::text || ' ' || e::text FROM ledger_entry e ORDER BY entry_id");
        assertEquals(ClearingStore.Kind.ALREADY_COMPLETE, clear(DAY).kind());
        assertEquals(before, dump());
        assertEquals(ledger, rows("SELECT xmin::text || ' ' || e::text FROM ledger_entry e ORDER BY entry_id"));

        RuntimeException refused = assertThrows(RuntimeException.class,
                () -> TestDatabase.execute(entry(BROKER_A, DAY, "CASH_DEPOSIT", 1L, null, 0L)));
        assertTrue(refused.getMessage().contains(String.valueOf(DAY)), refused.getMessage());
        TestDatabase.execute(entry(BROKER_A, NEXT, "CASH_DEPOSIT", 1L, null, 0L));   // the next date is open
    }

    /** A transaction holding the ledger: an uncommitted deposit, as an admin's would be. */
    private static Connection holdLedger(long participant, int date, long cash) throws SQLException {
        Connection c = TestDatabase.database().connect();
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
            s.execute(entry(participant, date, "CASH_DEPOSIT", cash, null, 0L));
        }
        return c;
    }

    /**
     * F2: a deposit of the date that began before the close (so V14's trigger let it in) and commits only once
     * clearing has started is waited for and counted: never lost.
     */
    @Test
    void aDepositCommittingWhileClearingWaitsIsCounted() throws Exception {
        trade();
        Connection deposit = holdLedger(BROKER_B, DAY, 3_000L);
        close();
        CompletableFuture<ClearingStore.Attempt> run = CompletableFuture.supplyAsync(() -> {
            try {
                return clear(DAY, 10_000L);
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
        await("clearing to wait on the lock", () -> "1".equals(TestDatabase.queryOne("SELECT count(*) FROM pg_locks"
                + " WHERE NOT granted AND relation = 'ledger_entry'::regclass")));
        deposit.commit();
        deposit.close();
        assertEquals(ClearingStore.Kind.COMPLETED, run.get(AWAIT_MS, TimeUnit.MILLISECONDS).kind());
        assertEquals(String.valueOf(1_000L + 3_000L + 13_000_000L), TestDatabase.queryOne("SELECT cash FROM account_balance"
                + " WHERE account_id = " + account(BROKER_B) + " AND business_date = " + NEXT));
    }

    /** A deposit of the date that comes while clearing holds the lock waits, then is refused: the date has closed. */
    @Test
    void aDepositArrivingDuringClearingIsRefusedOnceTheDateIsCleared() throws Exception {
        day();
        Connection hold = TestDatabase.database().connect();
        hold.setAutoCommit(false);
        try (Statement s = hold.createStatement()) {
            s.execute("LOCK TABLE clearing_run IN ACCESS EXCLUSIVE MODE");   // holds clearing after its ledger lock
        }
        CompletableFuture<ClearingStore.Attempt> run = CompletableFuture.supplyAsync(() -> {
            try {
                return clear(DAY);
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
        await("clearing to hold the ledger", () -> "1".equals(TestDatabase.queryOne("SELECT count(*) FROM pg_locks"
                + " WHERE granted AND mode = 'ShareRowExclusiveLock' AND relation = 'ledger_entry'::regclass")));
        CompletableFuture<Void> deposit = CompletableFuture.runAsync(
                () -> TestDatabase.execute(entry(BROKER_A, DAY, "CASH_DEPOSIT", 9L, null, 0L)));
        await("the deposit to wait", () -> "1".equals(TestDatabase.queryOne("SELECT count(*) FROM pg_locks WHERE NOT"
                + " granted AND relation = 'ledger_entry'::regclass")));
        hold.rollback();
        hold.close();
        assertEquals(ClearingStore.Kind.COMPLETED, run.get(AWAIT_MS, TimeUnit.MILLISECONDS).kind());
        Exception refused = assertThrows(Exception.class, () -> deposit.get(AWAIT_MS, TimeUnit.MILLISECONDS));
        assertTrue(String.valueOf(refused.getCause()).contains(String.valueOf(DAY)), String.valueOf(refused.getCause()));
        assertEquals("0", TestDatabase.queryOne("SELECT count(*) FROM ledger_entry WHERE cash_delta = 9"));
    }

    /** A lock not granted in time is 55P03, nothing is written, and the same run succeeds once the writer is done. */
    @Test
    void aLockTimeoutWritesNothing() throws Exception {
        trade();
        Connection deposit = holdLedger(BROKER_A, DAY, 1L);
        close();
        List<String> before = dump();
        SQLException timedOut = assertThrows(SQLException.class, () -> clear(DAY, 100L));
        assertTrue(Database.isLockTimeout(timedOut), timedOut.getSQLState());
        assertEquals(before, dump());
        assertEquals("PENDING", TestDatabase.queryOne("SELECT status FROM clearing_run WHERE business_date = " + DAY));
        deposit.rollback();
        deposit.close();
        assertEquals(ClearingStore.Kind.COMPLETED, clear(DAY, 100L).kind());
    }

    private static final class StubReporter implements ReporterStatus {
        @Override public String state() { return "RUNNING"; }
        @Override public long inboundSeq() { return 0L; }
        @Override public long outboundSeq() { return 0L; }
    }

    /**
     * The clearing thread backs off on a lock timeout (BACKING_OFF, the date still pending), retries on its back-off
     * schedule, and clears the date once the writer has gone. It never stays pending without a retry.
     */
    @Test
    void theClearingThreadBacksOffOnALockTimeoutAndRetries() throws Exception {
        trade();
        Connection deposit = holdLedger(BROKER_A, DAY, 5L);
        close();
        AtomicLong attempts = new AtomicLong();
        clearing = new Clearing(() -> {
            attempts.incrementAndGet();
            return TestDatabase.database().connect();
        }, new StubReporter(), () -> VenueStatus.sessionWord(true, NEXT, -1), () -> wallClock.addAndGet(10L),
                new ClearingTiming(60_000L, 10L, 100L, 1_000L, 5_000L, 50L));
        clearing.start();
        await("the back-off", () -> "BACKING_OFF".equals(clearing.state()));
        await("a retry", () -> attempts.get() >= 3L);
        assertEquals(-1, clearing.lastClearedDate());
        assertEquals("PENDING", TestDatabase.queryOne("SELECT status FROM clearing_run WHERE business_date = " + DAY));
        deposit.commit();
        deposit.close();
        await("the run", () -> clearing.lastClearedDate() == DAY);
        await("idle", () -> "IDLE".equals(clearing.state()));
        assertEquals(String.valueOf(50_000_000L + 7_000_000L + 5L - 5_999_800L), TestDatabase.queryOne("SELECT cash FROM"
                + " account_balance WHERE account_id = " + account(BROKER_A) + " AND business_date = " + NEXT));
    }
}
