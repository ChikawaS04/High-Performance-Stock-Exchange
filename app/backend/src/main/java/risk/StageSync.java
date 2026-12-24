package risk;

import config.ExchangeConfig;
import db.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Brings the stage in line with the database when no request can (P24-7a-2), on its own thread and with a connection
 * it opens only while it has something to do:
 * <ul>
 *   <li><b>At start-up</b>, before anything can trade: every external participant that is not ACTIVE is halted and its
 *       recovered orders are cancelled. The venue waits for that at most {@value #START_TIMEOUT_MS} ms; if the database
 *       has not answered by then it starts as it did before, and this thread goes on trying.</li>
 *   <li><b>After a commit nobody answered</b>: whether it happened is read under the participant's row lock, which the
 *       lost transaction held to its end, and the stage is told.</li>
 * </ul>
 * It works whether or not sign-in is enforced. Each task is retried until the database answers.
 */
public final class StageSync implements AutoCloseable {

    public static final String THREAD_NAME = "risk-sync";
    /** The bound on what a start waits for the halts. */
    public static final long START_TIMEOUT_MS = 5_000L;
    private static final long STOP_TIMEOUT_MS = 5_000L;
    private static final long MIN_BACKOFF_MS = 250L;
    private static final long MAX_BACKOFF_MS = 30_000L;
    private static final int STATEMENT_TIMEOUT_MS = 4_000;

    private static final Logger log = LoggerFactory.getLogger(StageSync.class);

    /** Something to do with a connection; true when done, false to try again. */
    private interface Task {
        boolean run(Connection c) throws SQLException;
    }

    private final RiskLoader.ConnectionSource connections;
    private final RiskStage stage;
    private final long startTimeoutMs;
    private final ConcurrentLinkedQueue<Task> tasks = new ConcurrentLinkedQueue<>();
    private final CountDownLatch started = new CountDownLatch(1);
    private final Thread thread = new Thread(this::run, THREAD_NAME);
    private volatile boolean stopping;
    private volatile boolean sent;

    StageSync(RiskLoader.ConnectionSource connections, RiskStage stage, long startTimeoutMs) {
        this.connections = connections;
        this.stage = stage;
        this.startTimeoutMs = startTimeoutMs;
        thread.setDaemon(true);
        stage.attach(this);
    }

    /** The venue's, or null without a database. */
    public static StageSync forVenue(ExchangeConfig config, RiskStage stage) {
        if (config.dbUrl() == null) return null;
        Database database = new Database(config.dbUrl(), config.dbUser(), config.dbPassword(), Database.Timing.API);
        return new StageSync(database::connect, stage, START_TIMEOUT_MS);
    }

    /**
     * Sends the start-up halts and waits for them, bounded. After recovery and before the port binds, so nothing a
     * suspended participant left resting can trade first.
     *
     * @return whether they went out in time
     */
    public boolean start() {
        long began = System.nanoTime();
        tasks.add(this::haltInactive);
        thread.start();
        boolean inTime = false;
        try {
            inTime = started.await(startTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long ms = (System.nanoTime() - began) / 1_000_000L;
        if (inTime) {
            log.info("Participants that are not active are halted ({} ms before the port binds)", ms);
        } else {
            log.error("The database did not say within {} ms which participants are suspended: the venue starts without"
                    + " halting them, and an order one of them left resting can fill until it answers. Retrying", ms);
        }
        return inTime;
    }

    /** SENT, or PENDING until the start-up halts have gone out. */
    String startHalts() {
        return sent ? "SENT" : "PENDING";
    }

    private boolean haltInactive(Connection c) throws SQLException {
        Map<Long, Long> halted = RiskStore.halted(c);
        c.commit();
        List<CompletableFuture<Integer>> answers = new ArrayList<>();
        for (Map.Entry<Long, Long> p : halted.entrySet()) {
            CompletableFuture<Integer> answer = new CompletableFuture<>();
            if (!put(new StageRequest.Status(p.getKey(), p.getValue(), true, answer))) return false;
            answers.add(answer);
        }
        int orders = 0;
        for (CompletableFuture<Integer> answer : answers) {
            Integer cancelled = RiskDesk.within(answer, STOP_TIMEOUT_MS);
            if (cancelled == null) return false;
            orders += cancelled;
        }
        sent = true;
        started.countDown();
        if (!halted.isEmpty()) {
            log.info("Halted {} participant(s) that are not active; {} resting order(s) cancelled", halted.size(), orders);
        }
        return true;
    }

    // ------------------------------------------------------------------ after a commit whose outcome is unknown

    /** Tells the stage what {@code participantId}'s status is now. */
    void checkStatus(long participantId) {
        queue(c -> {
            String status = locked(c, participantId);
            long version = RiskStore.statusVersions(c, List.of(participantId)).get(participantId);
            return put(new StageRequest.Status(participantId, version, !"ACTIVE".equals(status), new CompletableFuture<>()));
        });
    }

    /** Gives a hold back if its entry was not made. If it was, the loader gives it back with the entry. */
    void checkHold(long participantId, UUID id) {
        // Under the row lock, so a second attempt under the same id has not begun, or has ended.
        queue(c -> locked(c, participantId) != null
                && (!found(c, List.of(id)).isEmpty() || put(new StageRequest.Release(id))));
    }

    /** Ends a demo pause: after the entries that were made, or at once when none was. */
    void checkDemo(long participantId, UUID pause, Collection<UUID> entries) {
        queue(c -> locked(c, participantId) != null
                && put(new StageRequest.ResumeDemo(pause, found(c, entries))));
    }

    /** A request the stage had no room for, that must not be lost. */
    void later(StageRequest request) {
        queue(c -> put(request));
    }

    private void queue(Task task) {
        tasks.add(task);
        LockSupport.unpark(thread);
    }

    private static String locked(Connection c, long participantId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT status FROM participant WHERE participant_id = ? FOR NO KEY UPDATE")) {
            s.setLong(1, participantId);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    private static List<UUID> found(Connection c, Collection<UUID> ids) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (PreparedStatement s = c.prepareStatement("SELECT request_id FROM ledger_entry WHERE request_id = ANY (?)")) {
            s.setArray(1, c.createArrayOf("uuid", ids.toArray()));
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) out.add(r.getObject(1, UUID.class));
            }
        }
        return out;
    }

    private boolean put(StageRequest request) {
        while (!stage.ask(request)) {
            if (stopping) return false;
            LockSupport.parkNanos(1_000_000L);
        }
        return true;
    }

    // ------------------------------------------------------------------ the thread

    private void run() {
        long backoff = MIN_BACKOFF_MS;
        boolean logged = false;
        while (!stopping) {
            if (tasks.isEmpty()) {
                LockSupport.parkNanos(this, 100_000_000L);
                continue;
            }
            try (Connection c = connections.connect()) {
                c.setAutoCommit(false);
                try (Statement s = c.createStatement()) {
                    s.execute("SET statement_timeout = " + STATEMENT_TIMEOUT_MS);
                }
                c.commit();
                Task task;
                while (!stopping && (task = tasks.peek()) != null) {
                    if (!task.run(c)) throw new SQLException("not done");
                    c.commit();   // after the stage was told, so nobody else gets the row lock in between
                    tasks.poll();
                    backoff = MIN_BACKOFF_MS;
                    logged = false;
                }
            } catch (SQLException | RuntimeException e) {
                if (stopping) return;
                if (!logged) {
                    log.error("The risk stage cannot be brought in line with the database yet ({}). Retrying",
                            e instanceof SQLException sql ? Database.describe(sql) : e.toString());
                    logged = true;
                }
                LockSupport.parkNanos(this, backoff * 1_000_000L);
                backoff = Math.min(MAX_BACKOFF_MS, backoff * 2L);
            }
        }
    }

    @Override
    public void close() {
        stopping = true;
        if (thread.getState() == Thread.State.NEW) return;
        LockSupport.unpark(thread);
        try {
            thread.join(STOP_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
