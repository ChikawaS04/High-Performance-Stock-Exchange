package risk;

import clearing.Clearing;
import clearing.ClearingTiming;
import config.ExchangeConfig;
import db.RequiresTestDatabase;
import db.TestDatabase;
import gateway.OrderGateway;
import integration.JournaledVenue;
import model.OrdType;
import model.Prices;
import model.Side;
import model.TimeInForce;
import net.JsonToFix;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reporter.Reporter;
import reporter.ReporterTiming;
import session.SessionController;
import util.RiskStatus;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exposure across a restart (P24-6): the venue with the stage, the loader, the database and, where a date is cleared,
 * the Reporter and the real clearing. Orders arrive as raw FIX through the gateway. Every restart is a clean stop
 * and a new venue on the same data, so the rebuild reads the journal it left.
 */
@RequiresTestDatabase
class RiskRecoveryVenueTest {

    private static final long A = 5_001L;
    private static final long B = 5_002L;
    private static final long PX = 1_000_000L;
    private static final long TICK = Prices.TICK;
    private static final long CASH = 100_000L * PX;
    private static final long SHARES = 10_000L;
    private static final int DAY = JournaledVenue.BUSINESS_DATE;
    private static final Clock NEXT_DAY = Clock.fixed(Instant.parse("2026-11-03T17:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path root;

    private final List<String> refusals = Collections.synchronizedList(new ArrayList<>());
    private long traderA;
    private long traderB;

    @BeforeEach
    void firms() {
        TestDatabase.cleanAndMigrate();
        TestDatabase.execute("INSERT INTO admin_audit (ts, actor_kind, action) VALUES (1, 'SYSTEM', 'TEST')");
        for (long firm : new long[]{A, B}) {
            TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                    + " status, created_ts) VALUES (" + firm + ", 'Firm " + firm + "', 'EXTERNAL', 'FIRM', 'MEMBER',"
                    + " 'ACTIVE', 1)", "INSERT INTO account (participant_id) VALUES (" + firm + ")");
            TestDatabase.execute("INSERT INTO account_balance VALUES (" + account(firm) + ", " + DAY + ", " + CASH + ")");
            TestDatabase.execute("INSERT INTO account_position VALUES (" + account(firm) + ", " + DAY + ", 'ASML', " + SHARES + ")");
            TestDatabase.execute("INSERT INTO trader (participant_id, email, display_name, role, status, created_ts)"
                    + " VALUES (" + firm + ", 't" + firm + "@firm.test', 'T', 'TRADER', 'ACTIVE', 1)");
        }
        traderA = Long.parseLong(TestDatabase.queryOne("SELECT trader_id FROM trader WHERE participant_id = " + A));
        traderB = Long.parseLong(TestDatabase.queryOne("SELECT trader_id FROM trader WHERE participant_id = " + B));
    }

    private static String account(long firm) {
        return "(SELECT account_id FROM account WHERE participant_id = " + firm + ")";
    }

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for " + what);
            LockSupport.parkNanos(500_000L);
        }
    }

    /** One run of the venue on {@link #root}: as Main wires it, with the session started by {@code clock}. */
    private final class Run implements AutoCloseable {
        final JournaledVenue venue;
        final RiskStage stage;
        final OrderGateway gateway;
        final SessionController sessions;
        final AtomicLong receipts = new AtomicLong(1_000L);
        RiskLoader loader;
        Reporter reporter;
        Clearing clearing;

        Run(Clock clock, LongSupplier marketOpen) {
            venue = JournaledVenue.create(root);
            stage = venue.riskStage(marketOpen);
            gateway = JournaledVenue.gateway(stage, receipts::incrementAndGet);
            venue.start();
            sessions = SessionController.fromConfig(venue.config(), clock, gateway, Runnable::run, venue.pipeline());
            sessions.startup();
        }

        Run(Clock clock) {
            this(clock, () -> PX);
        }

        /** Starts the loader and waits for the accounts. */
        Run load() {
            Map<String, String> env = TestDatabase.venueEnvironment();
            env.put("AUTH_ENFORCED", "true");
            ExchangeConfig config = JournaledVenue.config(root, env);
            loader = RiskLoader.forVenue(config, stage, venue.pipeline().exposureHistory(), System::nanoTime);
            loader.start();
            await("the accounts", () -> "READY".equals(stage.state()));
            applied();
            return this;
        }

        private long probe = 9_000_000L;

        /**
         * Every update queued so far is applied: the stage applies what is queued before it polls a command, so once a
         * command sent now is through, so is everything before it. The probe is a house cancel of no order.
         */
        void applied() {
            house(JsonToFix.orderCancelRequest(probe++, 1L));
            settle();
        }

        /** The Reporter and the real clearing, as Main starts them. */
        void clearing() {
            reporter = new Reporter(TestDatabase.database()::connect, () -> { }, venue.journal(),
                    venue.pipeline().inboundRecording(), venue.pipeline().outboundRecording(),
                    new ReporterTiming(3, 20L, 10L, 100L, 1_000L, 5_000L, 5_000L), null);
            clearing = new Clearing(TestDatabase.database()::connect, reporter, venue.pipeline()::session,
                    System::nanoTime, new ClearingTiming(60_000L, 10L, 100L, 1_000L, 5_000L));
            reporter.onRunPending(clearing::wake);
            clearing.start();
            reporter.start();
        }

        /** Reads the database again and waits until the stage has applied it. */
        void reread() {
            long before = stage.loadedTs();
            loader.refresh();
            await("a read", () -> stage.loadedTs() > before);
            applied();
        }

        void external(long firm, byte[] frame) {
            gateway.onFrame(frame, firm, firm == A ? traderA : traderB,
                    (id, participant, reason) -> refusals.add(participant + " " + id + " " + reason));
        }

        void house(byte[] frame) {
            gateway.onFrame(frame);
        }

        /** Everything sent is refused or applied, and every event of it read by the stage. */
        void settle() {
            for (int i = 0; i < 2; i++) {
                await("the stage", stage::isDrained);
                await("the sequencer", () -> venue.pipeline().inboundRing().getMinimumGatingSequence()
                        == venue.pipeline().inboundRing().getCursor());
                await("the engine", () -> venue.pipeline().appliedSeq() == venue.pipeline().journaledSeq());
                await("the events", () -> venue.outbound().getRingBuffer().getMinimumGatingSequence()
                        == venue.outbound().getRingBuffer().getCursor());
            }
        }

        Exposure exposure(long firm) {
            return stage.book().exposure(firm);
        }

        @Override
        public void close() {
            if (loader != null) loader.close();
            if (clearing != null) assertTrue(clearing.stop());
            if (reporter != null) assertTrue(reporter.stop());
            venue.close();
        }
    }

    private static byte[] limit(long id, Side side, long price, long quantity, TimeInForce tif) {
        return JsonToFix.newOrderSingle(id, side, OrdType.LIMIT, price, quantity, "ASML", tif, 0L);
    }

    private static byte[] limit(long id, Side side, long price, long quantity) {
        return limit(id, side, price, quantity, TimeInForce.GTC);
    }

    /** What the stage holds for {@code firm}, every field the checks read. */
    private static String state(Exposure x) {
        assertNotNull(x);
        return "cash " + x.cash + ", position " + x.position + ", reserved " + x.reservedCash + ", open buys "
                + x.openBuyQuantity + ", open sells " + x.openSellQuantity + ", open orders " + x.openOrders + ", loaded "
                + x.loaded + ", broken " + x.broken + ", unpriced pegs " + x.unpricedPegs;
    }

    // ------------------------------------------------------------------ exposure after a restart

    /**
     * A seeded session of both firms against the house (limits, IOC, FOK, icebergs, cancels), with a close and the
     * next open half way, then a clean stop. The restarted stage holds what the stopped one held, field for field.
     */
    @ParameterizedTest
    @ValueSource(longs = {1L, 7L, 42L, 1_001L, 20_261_102L})
    void exposureAfterARestartIsExposureBeforeIt(long seed) {
        Random random = new Random(seed);
        String a;
        String b;
        try (Run run = new Run(JournaledVenue.CLOCK).load()) {
            long[] next = {1L, 1L};
            long houseId = 1_000_000L;
            for (int i = 0; i < 400; i++) {
                if (i == 200) {
                    run.settle();
                    run.sessions.close(DAY);
                    run.sessions.open(DAY + 1);
                }
                long price = PX + (random.nextInt(11) - 5) * TICK;
                long quantity = 1L + random.nextInt(40);
                Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
                int firmIndex = random.nextInt(2);
                long firm = firmIndex == 0 ? A : B;
                int kind = random.nextInt(10);
                if (kind >= 7) {
                    run.house(limit(houseId++, side, price, quantity));
                    continue;
                }
                long id = next[firmIndex]++;
                byte[] frame = switch (kind) {
                    case 0, 1, 2 -> limit(id, side, price, quantity);
                    case 3 -> limit(id, side, price, quantity, TimeInForce.IOC);
                    case 4 -> limit(id, side, price, quantity, TimeInForce.FOK);
                    case 5 -> JsonToFix.newOrderSingle(id, side, OrdType.LIMIT, price, 20L + quantity, "ASML",
                            TimeInForce.GTC, 5L);
                    default -> JsonToFix.orderCancelRequest(id, 1L + random.nextInt((int) id));
                };
                run.external(firm, frame);
            }
            run.settle();
            a = state(run.exposure(A));
            b = state(run.exposure(B));
        }
        try (Run run = new Run(NEXT_DAY).load()) {
            run.settle();
            assertEquals(a, state(run.exposure(A)), "seed " + seed + ", firm A");
            assertEquals(b, state(run.exposure(B)), "seed " + seed + ", firm B");
            assertEquals(RiskStatus.ClearingMismatches.NONE, run.stage.clearingMismatches());
        }
    }

    // ------------------------------------------------------------------ a date roll during the rebuild (amendment a)

    /**
     * Firm A rests a bid and has a deposit dated today; both firms trade. The venue stops and restarts the next day:
     * startup closes the stale day and opens the next one while the rebuild is held (the loader starts after), so
     * that close reaches the stage while A is pending (its recovered bid) and before B is known at all. Clearing of
     * the day then agrees with both, and the deposit is in A's next opening.
     */
    @Test
    void aStaleDayClosedDuringTheRebuildClearsWithNoMismatch() {
        String a;
        String b;
        try (Run run = new Run(JournaledVenue.CLOCK).load()) {
            run.house(limit(900L, Side.SELL, PX, 30L));
            run.external(A, limit(1L, Side.BUY, PX, 10L));                // fills 10
            run.external(B, limit(1L, Side.BUY, PX, 15L));                // fills 15
            run.external(A, limit(2L, Side.BUY, PX - TICK, 7L));          // rests
            TestDatabase.execute("INSERT INTO ledger_entry (account_id, business_date, kind, cash_delta, admin_audit_id,"
                    + " created_ts) VALUES (" + account(A) + ", " + DAY + ", 'CASH_DEPOSIT', " + 5L * PX + ", 1, 1)");
            run.reread();
            a = state(run.exposure(A));
            b = state(run.exposure(B));
            assertEquals(CASH + 5L * PX - 10L * PX, run.exposure(A).cash);
        }
        try (Run run = new Run(NEXT_DAY)) {
            run.settle();
            assertEquals(DAY + 1, run.stage.sessionDate(), "startup closed the stale day and opened the next");
            assertFalse(run.exposure(A).loaded, "A is pending: the close reached it before its wallet");
            assertNull(run.exposure(B), "B did nothing in this run yet");
            run.load();
            run.settle();
            assertEquals(a, state(run.exposure(A)));
            assertEquals(b, state(run.exposure(B)));

            run.clearing();
            await("clearing", () -> run.clearing.lastClearedDate() == DAY);
            run.reread();
            run.reread();
            assertEquals(RiskStatus.ClearingMismatches.NONE, run.stage.clearingMismatches());
            for (long firm : new long[]{A, B}) {
                long cash = Long.parseLong(TestDatabase.queryOne("SELECT cash FROM account_balance WHERE account_id = "
                        + account(firm) + " AND business_date = " + (DAY + 1)));
                long position = Long.parseLong(TestDatabase.queryOne("SELECT quantity FROM account_position WHERE"
                        + " account_id = " + account(firm) + " AND business_date = " + (DAY + 1)));
                Exposure x = run.exposure(firm);
                assertNull(x.compare(DAY, cash, position), "firm " + firm + " agrees with clearing");
                assertNotNull(x.compare(DAY, cash + 1L, position), "firm " + firm + "'s close of the day was taken");
            }
            assertEquals(CASH + 5L * PX - 10L * PX, Long.parseLong(TestDatabase.queryOne("SELECT cash FROM"
                    + " account_balance WHERE account_id = " + account(A) + " AND business_date = " + (DAY + 1))));
            assertEquals(List.of("CLEARING " + -10L * PX + " 10", "CASH_DEPOSIT " + 5L * PX + " 0"), TestDatabase.rows(
                    "SELECT kind, cash_delta, quantity_delta FROM ledger_entry WHERE account_id = " + account(A)
                            + " ORDER BY kind DESC"));
        }
        assertEquals(List.of(), refusals);
    }

    // ------------------------------------------------------------------ midnight restarts

    private static final Clock TWO_DAYS_ON = Clock.fixed(Instant.parse("2026-11-04T17:00:00Z"), ZoneOffset.UTC);

    /** A few fills for both firms, and a bid of A's left resting; ids from {@code first}. */
    private static void trade(Run run, long first) {
        run.house(limit(900_000L + first, Side.SELL, PX, 30L));
        run.external(A, limit(first, Side.BUY, PX, 10L));
        run.external(B, limit(first, Side.BUY, PX, 15L));
        run.house(limit(900_001L + first, Side.BUY, PX - TICK, 8L));
        run.external(B, limit(first + 1L, Side.SELL, PX - TICK, 3L));
        run.external(A, limit(first + 2L, Side.BUY, PX - 2L * TICK, 7L));   // rests
        run.settle();
    }

    private static void roll(Run run, int date) {
        run.settle();
        run.sessions.close(date);
        run.sessions.open(date + 1);
        run.settle();
    }

    /** Both firms agree with what clearing wrote after {@code date}, and the stage did take that close. */
    private static void agreesWithClearing(Run run, int date) {
        for (long firm : new long[]{A, B}) {
            long cash = Long.parseLong(TestDatabase.queryOne("SELECT cash FROM account_balance WHERE account_id = "
                    + account(firm) + " AND business_date = " + (date + 1)));
            long position = Long.parseLong(TestDatabase.queryOne("SELECT quantity FROM account_position WHERE"
                    + " account_id = " + account(firm) + " AND business_date = " + (date + 1)));
            Exposure x = run.exposure(firm);
            assertNull(x.compare(date, cash, position), "firm " + firm + " agrees with clearing of " + date);
            assertNotNull(x.compare(date, cash + 1L, position), "firm " + firm + "'s close of " + date + " was taken");
        }
    }

    /** Restarted after the close and before clearing: the rebuild reads that close from the journal. */
    @Test
    void aRestartAfterTheCloseAndBeforeClearingComparesThatClose() {
        String a;
        String b;
        try (Run run = new Run(JournaledVenue.CLOCK).load()) {
            trade(run, 1L);
            roll(run, DAY);
            trade(run, 10L);
            a = state(run.exposure(A));
            b = state(run.exposure(B));
        }
        try (Run run = new Run(NEXT_DAY).load()) {
            assertEquals(a, state(run.exposure(A)));
            assertEquals(b, state(run.exposure(B)));
            run.clearing();
            await("clearing", () -> run.clearing.lastClearedDate() == DAY);
            run.reread();
            run.reread();
            assertEquals(RiskStatus.ClearingMismatches.NONE, run.stage.clearingMismatches());
            agreesWithClearing(run, DAY);
        }
        assertEquals(List.of(), refusals);
    }

    /** Clearing behind by two dates (failed, or not run): the rebuild crosses both closes, and both agree later. */
    @Test
    void aRestartWithTwoDatesUnclearedComparesBoth() {
        String a;
        String b;
        try (Run run = new Run(JournaledVenue.CLOCK).load()) {
            trade(run, 1L);
            roll(run, DAY);
            trade(run, 10L);
            roll(run, DAY + 1);
            trade(run, 20L);
            a = state(run.exposure(A));
            b = state(run.exposure(B));
        }
        try (Run run = new Run(TWO_DAYS_ON).load()) {
            assertEquals(a, state(run.exposure(A)));
            assertEquals(b, state(run.exposure(B)));
            run.clearing();
            await("clearing", () -> run.clearing.lastClearedDate() == DAY + 1);
            run.reread();
            run.reread();
            assertEquals(RiskStatus.ClearingMismatches.NONE, run.stage.clearingMismatches());
            agreesWithClearing(run, DAY);
            agreesWithClearing(run, DAY + 1);
        }
        assertEquals(List.of(), refusals);
    }

    /**
     * A date cleared before the rebuild reads (as while the venue was down): its close is in the journal, so it is the
     * base. The wallet is clearing's opening and the scan starts at that close; nothing is compared for it.
     */
    @Test
    void aDateClearedBeforeTheRebuildIsItsBase() {
        String a;
        String b;
        try (Run run = new Run(JournaledVenue.CLOCK).load()) {
            trade(run, 1L);
            roll(run, DAY);
            trade(run, 10L);
            a = state(run.exposure(A));
            b = state(run.exposure(B));
        }
        try (Run run = new Run(NEXT_DAY)) {
            run.clearing();
            await("clearing", () -> run.clearing.lastClearedDate() == DAY);
            run.load();
            assertEquals(a, state(run.exposure(A)));
            assertEquals(b, state(run.exposure(B)));
            for (long firm : new long[]{A, B}) {
                assertNull(run.exposure(firm).compare(DAY, 0L, 0L), "the base's own close is not compared");
            }
            run.reread();
            assertEquals(RiskStatus.ClearingMismatches.NONE, run.stage.clearingMismatches());
        }
        assertEquals(List.of(), refusals);
    }

    // ------------------------------------------------------------------ recovered pegs (amendment b)

    private static byte[] peg(long id, long quantity) {
        return JsonToFix.newOrderSingle(id, Side.BUY, OrdType.PEG_MID, -1L, quantity, "ASML", TimeInForce.GTC, 0L);
    }

    /** With a trade in the journal, a recovered buy peg is reserved at the collar's top around it at once. */
    @Test
    void aRecoveredPegIsPricedFromTheLastTradeInTheJournal() {
        try (Run run = new Run(JournaledVenue.CLOCK).load()) {
            run.house(limit(900L, Side.SELL, PX + TICK, 5L));
            run.house(limit(901L, Side.BUY, PX + TICK, 1L));               // a trade at PX + TICK
            run.house(limit(902L, Side.BUY, PX - TICK, 5L));
            run.external(A, peg(1L, 10L));                                // rests at the mid
            run.settle();
            assertEquals(10L, run.exposure(A).openBuyQuantity);
        }
        try (Run run = new Run(JournaledVenue.CLOCK, () -> Prices.NA).load()) {
            run.settle();
            Exposure x = run.exposure(A);
            assertEquals(0, x.unpricedPegs);
            assertEquals(10L * RiskChecks.upper(PX + TICK, x.limits), x.reservedCash);
            run.external(A, limit(2L, Side.BUY, PX - TICK, 1L));
            run.settle();
            assertTrue(run.venue.engine().hasOpenOrder(A, 2L));
        }
        assertEquals(List.of(), refusals);
    }

    /**
     * With no reference at all (no trade in the journal, no candle, no market open), a recovered buy peg is never
     * reserved at zero or in part: the firm's NEWs are refused NO_REFERENCE_PRICE until a trade gives one, and the
     * peg is then reserved whole. The other firm, with no peg, is refused only by its own collar check.
     */
    @Test
    void aRecoveredPegWithoutAReferenceRefusesItsFirmUntilOneExists() {
        try (Run run = new Run(JournaledVenue.CLOCK).load()) {
            run.house(limit(900L, Side.SELL, PX + TICK, 5L));
            run.house(limit(902L, Side.BUY, PX - TICK, 5L));
            run.external(A, peg(1L, 10L));
            run.settle();
            assertEquals(10L, run.exposure(A).openBuyQuantity);
        }
        try (Run run = new Run(JournaledVenue.CLOCK, () -> Prices.NA).load()) {
            run.settle();
            Exposure x = run.exposure(A);
            assertEquals(1, x.unpricedPegs);
            assertEquals(0L, x.reservedCash, "nothing is reserved until it can be whole");
            assertEquals(10L, x.openBuyQuantity);
            run.external(A, limit(2L, Side.BUY, PX - TICK, 1L));
            run.external(A, JsonToFix.orderCancelRequest(3L, 99L));   // a cancel is not checked
            run.settle();
            assertEquals(List.of(A + " 2 NO_REFERENCE_PRICE"), refusals);

            run.house(limit(903L, Side.BUY, PX + TICK, 1L));              // the first trade
            run.settle();
            assertEquals(0, x.unpricedPegs);
            assertEquals(10L * RiskChecks.upper(PX + TICK, x.limits), x.reservedCash);
            run.external(A, limit(4L, Side.BUY, PX - TICK, 1L));
            run.settle();
            assertTrue(run.venue.engine().hasOpenOrder(A, 4L));
        }
        assertEquals(List.of(A + " 2 NO_REFERENCE_PRICE"), refusals);
    }
}
