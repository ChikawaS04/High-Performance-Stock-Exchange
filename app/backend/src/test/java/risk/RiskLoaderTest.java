package risk;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.RingBuffer;
import db.RequiresTestDatabase;
import db.TestDatabase;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.ExecutionEventType;
import event.OrderEvent;
import event.OrderEventFactory;
import model.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import util.RiskStatus;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static risk.RiskOrders.*;

/**
 * Accounts, limits and clearing's results from the database into a running stage (P24-5). The test writes the
 * database and plays the engine: it publishes the session and fill events the stage reads.
 */
@RequiresTestDatabase
class RiskLoaderTest {

    private static final int DAY = 20261102;
    private static final int NEXT = DAY + 1;

    private final RingBuffer<OrderEvent> inbound =
            RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024, new BusySpinWaitStrategy());
    private final RingBuffer<ExecutionEvent> outbound =
            RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1_024, new BusySpinWaitStrategy());
    private final List<Throwable> fatals = Collections.synchronizedList(new ArrayList<>());
    private final RiskStage stage = new RiskStage(inbound, outbound, 0L, () -> -1L, (c, t) -> fatals.add(t));
    private final AtomicBoolean down = new AtomicBoolean();
    private final AtomicLong clock = new AtomicLong();
    private final RiskLoader loader = new RiskLoader(() -> {
        if (down.get()) throw new SQLException("down");
        return TestDatabase.database().connect();
    }, "ASML", stage, clock::incrementAndGet, 600_000L);   // never by the poll: only a refresh reads again

    private long trader;

    @BeforeEach
    void accounts() {
        TestDatabase.cleanAndMigrate();
        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                + " status, created_ts) VALUES (1001, 'Firm', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                "INSERT INTO account (participant_id) VALUES (1001)");
        TestDatabase.execute("INSERT INTO trader (participant_id, email, display_name, role, status, created_ts)"
                + " VALUES (1001, 't@firm.test', 'T', 'TRADER', 'ACTIVE', 1)");
        trader = Long.parseLong(TestDatabase.queryOne("SELECT max(trader_id) FROM trader"));
        TestDatabase.execute("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'SYSTEM', 'TEST')");
        TestDatabase.execute("INSERT INTO candle VALUES ('ASML', 60000000000, 20261101, 1, 1, 1, 7, 1, 1, 1),"
                + " ('ASML', 120000000000, 20261101, 1, 1, 1, " + PX + ", 1, 1, 2)");
    }

    @AfterEach
    void stop() {
        loader.close();
        assertTrue(stage.stop(10_000L));
        assertTrue(fatals.isEmpty(), fatals::toString);
    }

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for " + what);
            LockSupport.parkNanos(500_000L);
        }
    }

    private void start() {
        stage.start();
        loader.start();
        session(ExecutionEventType.SESSION_OPENED, DAY);
        await("the first load", () -> "READY".equals(stage.state()));
    }

    /** Reads again, and waits until the stage has applied what that read found. */
    private void refresh() {
        long before = stage.loadedTs();
        loader.refresh();
        await("a read", () -> stage.loadedTs() > before);
    }

    private void session(ExecutionEventType type, int date) {
        event(e -> {
            e.eventType = type;
            e.businessDate = date;
        });
    }

    private void fill(Side side, long price, long quantity) {
        event(e -> {
            e.eventType = ExecutionEventType.ORDER_FILLED;
            e.aggressorSide = side == Side.BUY ? Side.SELL : Side.BUY;
            e.aggressorParticipantId = HOUSE;
            e.passiveParticipantId = FIRM;
            e.passiveOrderId = 900L;
            e.price = price;
            e.filledQuantity = quantity;
        });
    }

    private void event(java.util.function.Consumer<ExecutionEvent> set) {
        long s = outbound.next();
        ExecutionEvent e = outbound.get(s);
        e.commandSeq = -1L;
        e.filledQuantity = -1L;
        set.accept(e);
        outbound.publish(s);
        await("the event", () -> outbound.getMinimumGatingSequence() >= s);
    }

    /** What the stage answers one order, by trying it; a passed one is not answered by any engine here. */
    private String answer(OrderEvent e) {
        List<String> out = Collections.synchronizedList(new ArrayList<>());
        long before = inbound.getCursor();
        stage.publish(e, (id, participant, reason) -> out.add(reason.name()));
        await("an answer", () -> !out.isEmpty() || inbound.getCursor() > before);
        if (out.isEmpty()) {   // reject it, so it holds nothing
            event(r -> {
                r.eventType = ExecutionEventType.ORDER_REJECTED;
                r.commandSeq = inbound.getCursor() + 1L;
                r.orderId = e.orderId;
                r.ownerParticipantId = e.participantId;
            });
            return "PASSED";
        }
        return out.get(0);
    }

    private OrderEvent buy(long price, long quantity) {
        OrderEvent e = limit(1L, Side.BUY, price, quantity);
        e.traderId = trader;
        return e;
    }

    private OrderEvent sell(long quantity) {
        OrderEvent e = limit(2L, Side.SELL, PX, quantity);
        e.traderId = trader;
        return e;
    }

    /** The wallet is exactly {@code shares} worth of cash at PX and {@code position} shares. */
    private void assertWallet(long shares, long position) {
        await(shares + " shares of cash", () -> "PASSED".equals(answer(buy(PX, shares))));
        assertEquals("BUYING_POWER", answer(buy(PX, shares + 1L)));
        if (position > 0L) assertEquals("PASSED", answer(sell(position)));
        assertEquals("INSUFFICIENT_POSITION", answer(sell(position + 1L)));
    }

    private static String account() {
        return "(SELECT account_id FROM account WHERE participant_id = 1001)";
    }

    private static String deposit(int date, long cash) {
        return "INSERT INTO ledger_entry (account_id, business_date, kind, cash_delta, admin_audit_id, created_ts) VALUES ("
                + account() + ", " + date + ", 'CASH_DEPOSIT', " + cash + ", 1, 1)";
    }

    private static String shares(int date, long quantity) {
        return "INSERT INTO ledger_entry (account_id, business_date, kind, cash_delta, symbol, quantity_delta,"
                + " admin_audit_id, created_ts) VALUES (" + account() + ", " + date + ", 'SECURITIES_DEPOSIT', 0, 'ASML', "
                + quantity + ", 1, 1)";
    }

    private static void opening(int date, long cash, long position) {
        TestDatabase.execute("INSERT INTO account_balance VALUES (" + account() + ", " + date + ", " + cash + ")");
        TestDatabase.execute("INSERT INTO account_position VALUES (" + account() + ", " + date + ", 'ASML', " + position + ")");
    }

    private static void clear(int date, long cash, long position) {
        TestDatabase.transaction("INSERT INTO account_balance VALUES (" + account() + ", " + (date + 1) + ", " + cash + ")",
                "INSERT INTO account_position VALUES (" + account() + ", " + (date + 1) + ", 'ASML', " + position + ")",
                "INSERT INTO clearing_run (business_date, status, close_outbound_seq, started_ts, completed_ts,"
                        + " closed_ts, next_business_date, fill_count, volume) VALUES (" + date + ", 'COMPLETE', 1, 1, 1, 1, "
                        + (date + 1) + ", 0, 0)");
    }

    // ------------------------------------------------------------------ the migration

    @Test
    void theLimitsOfV17() {
        assertEquals(List.of("10000 50000000000 1000 100 null"), TestDatabase.rows("SELECT max_order_quantity,"
                + " max_order_notional, price_collar_bps, max_open_orders, max_position FROM risk_default"));
        assertEquals(List.of("2 100 2000000000 300 10 1000"), TestDatabase.rows("SELECT * FROM participant_risk_limit"));
        for (String bad : new String[]{"UPDATE risk_default SET max_order_quantity = 0",
                "UPDATE risk_default SET max_order_quantity = 1000001", "UPDATE risk_default SET price_collar_bps = 10001",
                "UPDATE risk_default SET max_order_notional = NULL", "INSERT INTO risk_default VALUES (2, 1, 1, 1, 1, 1)",
                "UPDATE participant_risk_limit SET max_order_notional = 1000000000000001",
                "INSERT INTO participant_risk_limit (participant_id) VALUES (77)"}) {
            assertThrows(RuntimeException.class, () -> TestDatabase.execute(bad), bad);
        }
    }

    // ------------------------------------------------------------------ the wallet

    @Test
    void theNewestOpeningRowAndTheEntriesSinceAreTheWallet() {
        opening(DAY - 2, 999L * PX, 999L);
        opening(DAY - 1, 10L * PX, 5L);
        TestDatabase.execute(deposit(DAY - 2, 500L * PX));   // before that row: already inside it
        TestDatabase.execute(deposit(DAY - 1, 2L * PX));
        TestDatabase.execute(shares(DAY, 3L));
        TestDatabase.execute(deposit(NEXT, 100L * PX));      // not until its date opens
        start();
        assertWallet(12L, 8L);
        fill(Side.BUY, PX, 2L);
        assertWallet(10L, 10L);
        session(ExecutionEventType.SESSION_CLOSED, DAY);
        session(ExecutionEventType.SESSION_OPENED, NEXT);
        refresh();
        assertWallet(110L, 10L);
    }

    @Test
    void anAccountWithoutCashOrSharesCanDoNothing() {
        start();
        assertEquals("BUYING_POWER", answer(buy(PX, 1L)));
        assertEquals("INSUFFICIENT_POSITION", answer(sell(1L)));
    }

    @Test
    void aDepositCountsOnceHoweverOftenItIsRead() {
        start();
        TestDatabase.execute(deposit(DAY, 10L * PX));
        TestDatabase.execute(shares(DAY, 4L));
        for (int i = 0; i < 3; i++) refresh();
        assertWallet(10L, 4L);
    }

    /** F8: ids are taken at insert and seen at commit, so a lower one can appear after a higher one. */
    @Test
    void anEntryThatCommitsAfterAYoungerOneIsNotMissed() throws Exception {
        start();
        try (Connection slow = TestDatabase.database().connect(); Statement s = slow.createStatement()) {
            slow.setAutoCommit(false);
            s.execute(deposit(DAY, 3L * PX));
            TestDatabase.execute(deposit(DAY, 4L * PX));
            refresh();
            assertWallet(4L, 0L);
            slow.commit();
        }
        refresh();
        assertWallet(7L, 0L);
    }

    @Test
    void limitsStatusAndTradersChangeWhileOrdersRun() {
        TestDatabase.execute(deposit(DAY, 1_000L * PX));
        start();
        assertEquals("PASSED", answer(buy(PX, 100L)));
        assertEquals("PRICE_COLLAR", answer(buy(PX + 110_000L, 1L)), "the newest candle closed at PX");
        TestDatabase.execute("INSERT INTO participant_risk_limit (participant_id, max_order_quantity) VALUES (1001, 50)");
        refresh();
        await("the override", () -> "ORDER_SIZE".equals(answer(buy(PX, 51L))));
        assertEquals("PASSED", answer(buy(PX, 50L)));
        assertEquals("PRICE_COLLAR", answer(buy(PX + 110_000L, 1L)), "the rest is still the default");
        TestDatabase.execute("UPDATE trader SET status = 'DISABLED' WHERE trader_id = " + trader);
        refresh();
        await("the trader", () -> "TRADER_INACTIVE".equals(answer(buy(PX, 1L))));
        TestDatabase.execute("UPDATE participant SET status = 'SUSPENDED' WHERE participant_id = 1001");
        refresh();
        await("the firm", () -> "PARTICIPANT_INACTIVE".equals(answer(buy(PX, 1L))));
        TestDatabase.execute("UPDATE participant SET status = 'ACTIVE' WHERE participant_id = 1001");
        TestDatabase.execute("UPDATE trader SET status = 'ACTIVE' WHERE trader_id = " + trader);
        refresh();
        await("both back", () -> "PASSED".equals(answer(buy(PX, 1L))));
    }

    @Test
    void anAccountOpenedWhileTheVenueRunsIsLoaded() {
        start();
        OrderEvent e = limit(1L, Side.BUY, PX, 1L);
        e.participantId = 1_002L;
        assertEquals("RISK_UNAVAILABLE", answer(e));
        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                + " status, created_ts) VALUES (1002, 'New', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                "INSERT INTO account (participant_id) VALUES (1002)");
        refresh();
        await("the account", () -> "BUYING_POWER".equals(answer(e)));
    }

    /** The last values go on being used, and /health says they are old. */
    @Test
    void aLostDatabaseLeavesTheLastValuesInUse() {
        TestDatabase.execute(deposit(DAY, 5L * PX));
        start();
        down.set(true);
        TestDatabase.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = current_database()"
                + " AND pid <> pg_backend_pid() AND usename = current_user");
        loader.refresh();
        await("STALE", () -> "STALE".equals(stage.state()));
        assertWallet(5L, 0L);
        TestDatabase.execute(deposit(DAY, 1L * PX));
        down.set(false);
        loader.refresh();
        await("READY", () -> "READY".equals(stage.state()));
        assertWallet(6L, 0L);
    }

    @Test
    void untilTheFirstReadEverythingIsRefused() {
        down.set(true);
        stage.start();
        loader.start();
        assertEquals("LOADING", stage.state());
        session(ExecutionEventType.SESSION_OPENED, DAY);
        assertEquals("RISK_UNAVAILABLE", answer(buy(PX, 1L)));
        assertEquals("LOADING", stage.state());
        assertEquals(-1L, stage.loadedTs());
    }

    // ------------------------------------------------------------------ a date roll (amendment c)

    /** Fills before and after midnight and a deposit, cleared late: by V14's rule, then with a wrong row. */
    @Test
    void clearingIsComparedAcrossADateRollAndChangesNothing() {
        TestDatabase.execute(deposit(DAY, 20L * PX));
        TestDatabase.execute(shares(DAY, 20L));
        start();
        assertWallet(20L, 20L);
        fill(Side.BUY, PX, 5L);
        fill(Side.SELL, PX, 2L);
        TestDatabase.execute(deposit(DAY, 4L * PX));
        refresh();
        assertWallet(21L, 23L);
        session(ExecutionEventType.SESSION_CLOSED, DAY);
        session(ExecutionEventType.SESSION_OPENED, NEXT);
        fill(Side.SELL, PX, 3L);
        assertWallet(24L, 20L);

        clear(DAY, 21L * PX, 23L);
        refresh();
        refresh();
        assertWallet(24L, 20L);
        assertEquals(RiskStatus.ClearingMismatches.NONE, stage.clearingMismatches());

        session(ExecutionEventType.SESSION_CLOSED, NEXT);
        session(ExecutionEventType.SESSION_OPENED, NEXT + 1);
        clear(NEXT, 25L * PX, 19L);
        String line = "Clearing of " + NEXT + " and the risk stage disagree for participant " + FIRM + ": cash "
                + 25L * PX + " cleared, " + 24L * PX + " at the stage's close; position 19 cleared, 20 at the stage's close";
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream original = System.err;
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            refresh();
            await("the mismatch", () -> stage.clearingMismatches().count() > 0);
            refresh();   // the loader logs what the stage found on its next pass
            await("the mismatch in the log", () -> captured.toString(StandardCharsets.UTF_8).contains(line));
            refresh();
            refresh();
        } finally {
            System.setErr(original);
        }
        String log = captured.toString(StandardCharsets.UTF_8);
        assertEquals(log.indexOf(line), log.lastIndexOf(line), "logged once, with both values");
        assertEquals(new RiskStatus.ClearingMismatches(1, NEXT), stage.clearingMismatches());
        assertWallet(24L, 20L);
        assertEquals(0, stage.brokenAccounts());
    }

    // ------------------------------------------------------------------ the rebuild (P24-6)

    /** An outbound recording for the loader: a scan that can be held, fail with a gap, or give fills. */
    private static final class History implements ExposureHistory {
        volatile long through = 0L;
        volatile long published = 0L;
        volatile long recordingId = 3L;
        volatile long recordingTs = 30L;
        volatile int gaps;
        final java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        volatile boolean hold;
        final AtomicLong scans = new AtomicLong();
        final List<ExecutionEvent> events = new ArrayList<>();

        @Override public long throughSeq() { return through; }
        @Override public long publishedSeq() { return published; }
        @Override public long outboundRecordingId() { return recordingId; }
        @Override public long outboundRecordingTs() { return recordingTs; }

        @Override
        public void scan(long afterSeq, java.util.function.Consumer<ExecutionEvent> visitor) {
            scans.incrementAndGet();
            if (hold) {
                try {
                    assertTrue(held.await(20, java.util.concurrent.TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            if (gaps > 0) {
                gaps--;
                throw new Gap("outbound seq " + (afterSeq + 1) + " is not in the recording");
            }
            for (ExecutionEvent e : events) if (e.seq > afterSeq && e.seq <= through) visitor.accept(e);
        }
    }

    private RiskLoader rebuilding;

    @AfterEach
    void stopRebuilding() {
        if (rebuilding != null) rebuilding.close();
    }

    private void startRebuilding(History history) {
        rebuilding = new RiskLoader(() -> TestDatabase.database().connect(), "ASML", stage, history, clock::incrementAndGet,
                600_000L);
        stage.start();
        rebuilding.start();
        session(ExecutionEventType.SESSION_OPENED, DAY);
    }

    private static ExecutionEvent recordedFill(long seq, Side firmSide, long price, long quantity) {
        ExecutionEvent e = new ExecutionEvent();
        e.seq = seq;
        e.eventType = ExecutionEventType.ORDER_FILLED;
        e.aggressorSide = firmSide == Side.BUY ? Side.SELL : Side.BUY;
        e.aggressorParticipantId = HOUSE;
        e.passiveParticipantId = FIRM;
        e.passiveOrderId = 900L;
        e.price = price;
        e.filledQuantity = quantity;
        return e;
    }

    /** While the scan runs the state is LOADING (REBUILDING) and the account's NEWs are refused; then it trades. */
    @Test
    void untilTheRebuildEndsTheAccountIsRefusedAndTheStateSaysWhy() {
        opening(DAY, 10L * PX, 5L);
        History history = new History();
        history.through = 2L;
        history.published = 2L;
        history.events.add(recordedFill(2L, Side.SELL, PX, 3L));   // sold 3 before the restart
        history.hold = true;
        startRebuilding(history);
        await("the scan", () -> history.scans.get() == 1L);
        assertEquals("LOADING", stage.state());
        assertEquals(RiskLoader.REBUILDING, stage.reason());
        assertEquals("RISK_UNAVAILABLE", answer(buy(PX, 1L)));
        history.held.countDown();
        await("the rebuild", () -> "READY".equals(stage.state()));
        assertNull(stage.reason());
        assertWallet(13L, 2L);
        assertTrue(rebuilding.rebuildNanos() > 0L);
    }

    /** A recording that cannot give every fill since the base leaves the accounts refused, retried each poll. */
    @Test
    void aGapInTheRecordingIsRefusedAndRetried() {
        opening(DAY, 10L * PX, 5L);
        History history = new History();
        history.through = 2L;
        history.published = 2L;
        history.events.add(recordedFill(2L, Side.BUY, PX, 1L));
        history.gaps = 1;
        startRebuilding(history);
        await("the refusal", () -> "UNAVAILABLE".equals(stage.state()));
        assertEquals(RiskLoader.JOURNAL_GAP, stage.reason());
        assertEquals("RISK_UNAVAILABLE", answer(buy(PX, 1L)));
        rebuilding.refresh();
        await("the retry", () -> "READY".equals(stage.state()));
        assertWallet(9L, 6L);
    }

    /** A database cleared past what this journal published belongs to another history: nothing is loaded. */
    @Test
    void aClearingAheadOfTheJournalIsRefusedUntilTheVenueCatchesUp() {
        opening(DAY - 1, 10L * PX, 5L);
        TestDatabase.transaction("INSERT INTO account_balance VALUES (" + account() + ", " + DAY + ", " + 10L * PX + ")",
                "INSERT INTO account_position VALUES (" + account() + ", " + DAY + ", 'ASML', 5)",
                "INSERT INTO clearing_run (business_date, status, close_outbound_seq, started_ts, completed_ts,"
                        + " closed_ts, next_business_date, fill_count, volume) VALUES (" + (DAY - 1) + ", 'COMPLETE', 40,"
                        + " 1, 1, 1, " + DAY + ", 0, 0)");
        History history = new History();
        history.through = 30L;
        history.published = 30L;
        startRebuilding(history);
        await("the refusal", () -> "UNAVAILABLE".equals(stage.state()));
        assertEquals(RiskLoader.CLEARING_AHEAD, stage.reason());
        assertEquals("RISK_UNAVAILABLE", answer(buy(PX, 1L)));
        assertEquals(0L, history.scans.get(), "nothing is read from a journal the database does not belong to");
        history.published = 40L;   // a stand-in for a database that matches: the check is the published seq
        history.through = 40L;
        rebuilding.refresh();
        await("the retry", () -> "READY".equals(stage.state()));
        assertWallet(10L, 5L);
    }

    /** The Reporter's checkpoint naming another outbound recording means another journal: nothing is loaded. */
    @Test
    void aCheckpointOfAnotherRecordingIsRefused() {
        opening(DAY, 10L * PX, 5L);
        TestDatabase.execute("UPDATE reporter_checkpoint SET outbound_recording_id = 3, outbound_recording_ts = 31");
        History history = new History();
        startRebuilding(history);
        await("the refusal", () -> "UNAVAILABLE".equals(stage.state()));
        assertEquals(RiskLoader.JOURNAL_MISMATCH, stage.reason());
        assertEquals("RISK_UNAVAILABLE", answer(buy(PX, 1L)));
        TestDatabase.execute("UPDATE reporter_checkpoint SET outbound_recording_ts = 30");
        rebuilding.refresh();
        await("the retry", () -> "READY".equals(stage.state()));
        assertWallet(10L, 5L);
    }
}
