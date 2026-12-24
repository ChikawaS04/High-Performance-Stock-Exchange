package risk;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.RingBuffer;
import db.RequiresTestDatabase;
import db.TestDatabase;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.OrderEvent;
import event.OrderEventFactory;
import model.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static risk.RiskOrders.*;

/** Statuses from the database into the stage: the order they committed in, and the halts of a start (P24-7a-2). */
@RequiresTestDatabase
class StageSyncTest {

    private final RingBuffer<OrderEvent> inbound =
            RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024, new BusySpinWaitStrategy());
    private final RingBuffer<ExecutionEvent> outbound =
            RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1_024, new BusySpinWaitStrategy());
    private final EventPoller<OrderEvent> engine = inbound.newPoller();
    private final List<Throwable> fatals = Collections.synchronizedList(new ArrayList<>());
    private final RiskStage stage = new RiskStage(inbound, outbound, 0L, () -> PX, (c, t) -> fatals.add(t));
    private final AtomicBoolean down = new AtomicBoolean();
    private final RiskLoader.ConnectionSource source = () -> {
        if (down.get()) throw new SQLException("down", "08001");
        return TestDatabase.database().connect();
    };
    private final RiskLoader loader = new RiskLoader(source, "ASML", stage, System::nanoTime, 600_000L);
    private StageSync sync;

    @BeforeEach
    void firms() {
        TestDatabase.cleanAndMigrate();
        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type,"
                + " status, created_ts) VALUES (1001, 'Firm', 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1)",
                "INSERT INTO account (participant_id) VALUES (1001)");
        stage.start();
    }

    @AfterEach
    void stop() {
        if (sync != null) sync.close();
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

    private static final String SUSPEND = "UPDATE participant SET status = 'SUSPENDED' WHERE participant_id = 1001";
    private static final String REACTIVATE = "UPDATE participant SET status = 'ACTIVE' WHERE participant_id = 1001";

    private static String audit(String action, String outcome) {
        return "INSERT INTO admin_audit (ts, actor_kind, action, participant_id, outcome" + ("OK".equals(outcome) ? "" : ", reason")
                + ") VALUES (1, 'SYSTEM', '" + action + "', 1001, '" + outcome + "'" + ("OK".equals(outcome) ? "" : ", 'NO'") + ")";
    }

    private static long newestAudit() {
        return Long.parseLong(TestDatabase.queryOne("SELECT max(audit_id) FROM admin_audit"));
    }

    private boolean halted() {
        return stage.halted().length == 1 && stage.halted()[0] == 1001L;
    }

    private void refresh() {
        long before = stage.loadedTs();
        loader.refresh();
        await("a read", () -> stage.loadedTs() > before && stage.isDrained());
    }

    private void loaded() {
        loader.start();
        long at = outbound.next();
        ExecutionEvent open = outbound.get(at);
        open.eventType = event.ExecutionEventType.SESSION_OPENED;
        open.businessDate = 20261102;
        outbound.publish(at);
        await("the first load", () -> "READY".equals(stage.state()));
    }

    /**
     * Amendment b. A suspension holds the row lock and has its audit id; meanwhile a refused attempt, which takes no
     * lock, commits a newer id. A read then sees ACTIVE beside that newer id, and must not lift the halt by it.
     */
    @Test
    void aRefusedAttemptsRowNeverLiftsASuspension() throws Exception {
        loaded();
        long suspension;
        try (Connection c = TestDatabase.database().connect(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute(SUSPEND);
            s.execute(audit("PARTICIPANT_SUSPENDED", "OK"));
            try (var r = s.executeQuery("SELECT max(audit_id) FROM admin_audit")) {
                r.next();
                suspension = r.getLong(1);
            }
            TestDatabase.execute(audit("PARTICIPANT_REACTIVATED", "REFUSED"));
            assertTrue(newestAudit() > suspension);
            // As if the commit were done and the halt had come, while the loader's snapshot is still from before it.
            assertTrue(stage.ask(new StageRequest.Status(1001L, suspension, true, new CompletableFuture<>())));
            await("the halt", this::halted);
            refresh();
            assertTrue(halted(), "the read saw ACTIVE with an older id");
            c.commit();
        }
        refresh();
        assertTrue(halted());
        TestDatabase.transaction(REACTIVATE, audit("PARTICIPANT_REACTIVATED", "OK"));
        refresh();
        await("the lift", () -> !halted());
    }

    /** A halt sent again has a newer row, done, under a name of its own: the version stays the suspension's. */
    @Test
    void aRepeatedHaltsRowIsNotAVersion() throws Exception {
        loaded();
        TestDatabase.transaction(SUSPEND, audit("PARTICIPANT_SUSPENDED", "OK"));
        long suspension = newestAudit();
        TestDatabase.execute(audit("PARTICIPANT_HALT_REPEATED", "OK"));
        assertTrue(newestAudit() > suspension);
        try (Connection c = TestDatabase.database().connect()) {
            assertEquals(java.util.Map.of(1001L, suspension), RiskStore.statusVersions(c, List.of(1001L)));
            assertEquals(java.util.Map.of(1001L, suspension), RiskStore.halted(c));
        }
        refresh();
        await("the halt", this::halted);
        TestDatabase.transaction(REACTIVATE, audit("PARTICIPANT_REACTIVATED", "OK"));
        refresh();
        await("the lift", () -> !halted());
    }

    /** The loader alone brings a status the stage was never told of. */
    @Test
    void theLoaderCarriesAStatusOnItsOwn() {
        loaded();
        TestDatabase.transaction(SUSPEND, audit("PARTICIPANT_SUSPENDED", "OK"));
        refresh();
        await("the halt", this::halted);
        TestDatabase.transaction(REACTIVATE, audit("PARTICIPANT_REACTIVATED", "OK"));
        refresh();
        await("the lift", () -> !halted());
    }

    /** Amendment f. The start goes on, /health says PENDING, and the halts are sent when the database answers. */
    @Test
    void aDatabaseThatIsDownAtTheStartIsRetriedUntilTheHaltsAreSent() {
        TestDatabase.transaction(SUSPEND, audit("PARTICIPANT_SUSPENDED", "OK"));
        assertTrue(stage.offer(new RiskUpdate.Open(1001L, false, wide(), PX, 0L)));
        down.set(true);
        sync = new StageSync(source, stage, 300L);
        assertEquals("PENDING", stage.startHalts());
        long began = System.nanoTime();
        assertFalse(sync.start());
        assertTrue(System.nanoTime() - began < 5_000_000_000L, "bounded");
        assertEquals("PENDING", stage.startHalts());
        down.set(false);
        await("the halts", () -> "SENT".equals(stage.startHalts()));
        assertTrue(halted());
    }

    @Test
    void theHaltsAreSentBeforeTheStartGoesOn() {
        TestDatabase.transaction(SUSPEND, audit("PARTICIPANT_SUSPENDED", "OK"));
        sync = new StageSync(source, stage, StageSync.START_TIMEOUT_MS);
        assertTrue(sync.start());
        assertTrue(halted());
        assertEquals("SENT", stage.startHalts());
    }

    /**
     * Amendments b and f, measured: the read every 5 s with 100,000 audit rows, every one of the firm's, and what the
     * read before the port binds adds.
     */
    @Test
    void theStatusReadStaysCheapWithAHundredThousandAuditRows() throws Exception {
        TestDatabase.transaction("INSERT INTO participant (participant_id, name, participant_type, kind, access_type, status,"
                + " created_ts) SELECT g, 'Firm ' || g, 'EXTERNAL', 'FIRM', 'MEMBER', 'ACTIVE', 1 FROM generate_series(2001, 2100) g",
                "INSERT INTO account (participant_id) SELECT g FROM generate_series(2001, 2100) g");
        TestDatabase.load("INSERT INTO admin_audit (ts, actor_kind, action, participant_id) SELECT 1, 'SYSTEM',"
                + " CASE WHEN g <= 100 THEN 'PARTICIPANT_SUSPENDED' ELSE 'LEDGER_DEPOSIT' END, 2001 + g % 100 FROM"
                + " generate_series(1, 100000) g");
        TestDatabase.load("ANALYZE admin_audit");
        List<Long> suspended = java.util.stream.LongStream.rangeClosed(2001, 2010).boxed().toList();
        timed("10 suspended of 100 firms with 1,000 audit rows each", suspended);
        timed("nobody suspended (nothing to read)", List.of());
        TestDatabase.load("INSERT INTO admin_audit (ts, actor_kind, action, participant_id) SELECT 1, 'SYSTEM',"
                + " CASE WHEN g = 1 THEN 'PARTICIPANT_SUSPENDED' ELSE 'LEDGER_DEPOSIT' END, 1001 FROM"
                + " generate_series(1, 100000) g");
        TestDatabase.load("ANALYZE admin_audit");
        timed("the worst case, one firm with 100,000 rows after its suspension", List.of(1001L));
        long[] starts = new long[10];
        for (int i = 0; i < starts.length; i++) {
            StageSync one = new StageSync(source, stage, StageSync.START_TIMEOUT_MS);
            long from = System.nanoTime();
            assertTrue(one.start());
            starts[i] = System.nanoTime() - from;
            one.close();
        }
        java.util.Arrays.sort(starts);
        System.out.printf("StageSyncTest: the read before the port binds, nobody suspended: median %.0f ms, max %.0f ms%n",
                starts[5] / 1e6, starts[9] / 1e6);
    }

    private static void timed(String what, List<Long> participants) throws Exception {
        try (Connection c = TestDatabase.database().connect()) {
            long[] nanos = new long[200];
            for (int i = 0; i < nanos.length; i++) {
                long from = System.nanoTime();
                assertEquals(participants.size(), RiskStore.statusVersions(c, participants).size());
                nanos[i] = System.nanoTime() - from;
            }
            java.util.Arrays.sort(nanos);
            System.out.printf("StageSyncTest: status read, %s: p50 %.2f ms, p99 %.2f ms%n", what, nanos[100] / 1e6,
                    nanos[198] / 1e6);
            assertTrue(nanos[100] < 500_000_000L);
        }
    }
}
