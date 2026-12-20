package risk;

import config.ExchangeConfig;
import db.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

/**
 * Brings the external accounts from the database to the risk stage (P24-5): wallets, limits, statuses, the newest
 * candle close and what clearing wrote. Its own thread and one connection, off the order path (SRS 5.9). It runs only
 * while sign-in is enforced: without it nobody but the house can trade, and the house is never checked.
 *
 * <p>Every {@value #POLL_MS} ms, and at once after {@link #refresh}, it reads one repeatable-read state of the
 * database and queues what changed. The stage applies it between two commands.
 *
 * <p><b>A wallet is read once.</b> An account is opened with its newest opening row and the ledger entries from that
 * row's date on. After that only new entries move it, each once, and its fills, which the stage sees itself. A later
 * opening row is never loaded over it: clearing's result for a date is sent to be compared with what the stage had at
 * that date's close. A CLEARING entry is therefore skipped for a loaded account, since it is those fills again.
 *
 * <p><b>Entries are recognised by id, not by order.</b> Two transactions can commit their ids out of order, so
 * "above the last one seen" could miss one. Every id from the newest cleared date on is remembered. No entry can be
 * dated into a cleared date (V14), so nothing older can appear. An entry dated after the open session waits for its
 * date.
 *
 * <p><b>A database that does not answer</b> stops none of this: orders are checked against the last values, the
 * state is STALE and the loader retries with back-off.
 */
public final class RiskLoader implements AutoCloseable {

    /** Where connections come from; a seam for tests. */
    @FunctionalInterface
    public interface ConnectionSource {
        Connection connect() throws SQLException;
    }

    public static final String THREAD_NAME = "risk-loader";
    static final long POLL_MS = 5_000L;
    /** While the first session has not opened there is nothing to load against yet. */
    private static final long WAIT_FOR_SESSION_MS = 50L;
    private static final long MAX_BACKOFF_MS = 30_000L;
    private static final long STOP_TIMEOUT_MS = 5_000L;

    private static final Logger log = LoggerFactory.getLogger(RiskLoader.class);

    private final ConnectionSource connections;
    private final String symbol;
    private final RiskStage stage;
    private final LongSupplier clock;
    private final long pollMs;
    private final Thread thread;

    private volatile boolean stopping;
    private volatile boolean refresh;
    private volatile String state = "LOADING";
    private volatile long loadedTs = -1L;

    // Loader thread only.
    private final Map<Long, RiskStore.Account> known = new HashMap<>();
    /** The date of the opening row each account was loaded with: every entry dated before it is already inside it. */
    private final Map<Long, Integer> openedFrom = new HashMap<>();
    /** Entry ids already counted, with their dates. */
    private final Map<Long, Integer> seen = new HashMap<>();
    private final Set<Long> disabled = new HashSet<>();
    private long lastClose = -1L;
    /** The newest cleared date of the last read: entries are looked for from here on. */
    private int since;
    private boolean started;

    RiskLoader(ConnectionSource connections, String symbol, RiskStage stage, LongSupplier clock, long pollMs) {
        this.connections = connections;
        this.symbol = symbol;
        this.stage = stage;
        this.clock = clock;
        this.pollMs = pollMs;
        this.thread = new Thread(this::run, THREAD_NAME);
        this.thread.setDaemon(true);
    }

    /**
     * The venue's loader, not yet started, or null when there is nothing to load for: sign-in is not enforced, or
     * the stage refuses every external order anyway.
     */
    public static RiskLoader forVenue(ExchangeConfig config, RiskStage stage, LongSupplier clock) {
        if (!config.authSettings().enforced()) {
            log.info("Risk accounts off: sign-in is not enforced, so every order is the house's");
            return null;
        }
        if (!stage.available()) {
            log.warn("External orders are refused ({}): {}", RiskReason.RISK_UNAVAILABLE, stage.reason());
            return null;
        }
        return new RiskLoader(Database.from(config)::connect, config.sessionSymbol(), stage, clock, POLL_MS);
    }

    public void start() {
        started = true;
        stage.attach(this);
        thread.start();
    }

    /** Reads again now: for whoever has just committed a change (P24-7a). Any thread, never blocks. */
    public void refresh() {
        refresh = true;
        LockSupport.unpark(thread);
    }

    /** LOADING, READY or STALE. Any thread. */
    String state() {
        return state;
    }

    long loadedTs() {
        return loadedTs;
    }

    @Override
    public void close() {
        stopping = true;
        if (!started) return;
        LockSupport.unpark(thread);
        try {
            thread.join(STOP_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) log.warn("The risk loader did not stop within {} ms; it is waiting on the database", STOP_TIMEOUT_MS);
    }

    private void run() {
        long backoff = 1_000L;
        while (!stopping) {
            if (stage.sessionDate() == 0) {
                park(WAIT_FOR_SESSION_MS);
                continue;
            }
            try (Connection connection = connections.connect()) {
                connection.setAutoCommit(false);
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                connection.setReadOnly(true);
                RiskStore store = new RiskStore(connection, symbol);
                while (!stopping) {
                    refresh = false;
                    load(store, connection);
                    if (stopping) return;
                    loadedTs = clock.getAsLong();
                    if (!"READY".equals(state)) log.info("Risk accounts loaded: {} external account(s)", known.size());
                    state = "READY";
                    backoff = 1_000L;
                    logNotices();
                    if (!refresh) park(pollMs);
                    logNotices();
                }
            } catch (SQLException | RuntimeException e) {
                if (stopping) return;
                if (!"STALE".equals(state)) {
                    log.error("Cannot read the risk accounts; {}. Retrying", loadedTs < 0
                            ? "external orders are refused until they are read" : "orders are checked against the last values", e);
                }
                if (loadedTs >= 0) state = "STALE";
                park(backoff);
                backoff = Math.min(MAX_BACKOFF_MS, backoff * 2L);
            }
        }
    }

    /** One state of the database, read whole before anything is queued: a failure half way changes nothing. */
    private void load(RiskStore store, Connection connection) throws SQLException {
        int today = stage.sessionDate();
        List<RiskStore.Account> accounts = store.accounts();
        Map<Long, RiskStore.Wallet> wallets = new HashMap<>();
        for (RiskStore.Account a : accounts) {
            if (!known.containsKey(a.participantId())) wallets.put(a.participantId(), store.wallet(a.accountId(), today));
        }
        boolean first = loadedTs < 0;
        int complete = store.lastComplete();
        List<RiskStore.Entry> entries = known.isEmpty() ? List.of() : store.entriesSince(since);
        List<RiskStore.Opening> openings = first ? List.of() : store.openingsAfter(since);
        long[] disabledNow = store.disabledTraders();
        long close = first ? store.lastClose() : lastClose;
        connection.commit();

        if (close != lastClose) {
            send(new RiskUpdate.LastClose(close));
            lastClose = close;
        }
        Set<Long> disabledSet = new HashSet<>();
        for (long id : disabledNow) disabledSet.add(id);
        if (!disabledSet.equals(disabled)) {
            send(new RiskUpdate.DisabledTraders(disabledNow));
            disabled.clear();
            disabled.addAll(disabledSet);
        }
        // Entries before openings: a DEMO_RESET is dated into the date it is cleared with.
        for (RiskStore.Entry e : entries) {
            if (!known.containsKey(e.participantId()) || e.businessDate() > today
                    || e.businessDate() < openedFrom.get(e.participantId()) || seen.putIfAbsent(e.entryId(), e.businessDate()) != null || e.clearing()) {
                continue;
            }
            send(new RiskUpdate.Ledger(e.participantId(), e.businessDate(), e.cashDelta(), e.quantityDelta()));
        }
        for (RiskStore.Opening o : openings) {
            if (known.containsKey(o.participantId())) {
                send(new RiskUpdate.Cleared(o.participantId(), o.businessDate(), o.cash(), o.position()));
            }
        }
        for (RiskStore.Account a : accounts) {
            RiskStore.Account before = known.put(a.participantId(), a);
            if (before == null) {
                open(a, wallets.get(a.participantId()), today);
            } else if (!before.equals(a)) {
                send(new RiskUpdate.Change(a.participantId(), a.active(), a.limits()));
            }
        }
        since = complete;
        int from = since;
        seen.values().removeIf(date -> date < from);
    }

    private void open(RiskStore.Account a, RiskStore.Wallet w, int today) {
        openedFrom.put(a.participantId(), w.from());
        long cash = w.cash();
        long position = w.position();
        try {
            for (RiskStore.Entry e : w.entries()) {
                if (e.businessDate() > today) continue;
                seen.put(e.entryId(), e.businessDate());
                cash = Math.addExact(cash, e.cashDelta());
                position = Math.addExact(position, e.quantityDelta());
            }
        } catch (ArithmeticException e) {
            cash = Long.MAX_VALUE;   // out of range: the stage marks the account broken and refuses its orders
        }
        send(new RiskUpdate.Open(a.participantId(), a.active(), a.limits(), cash, position));
    }

    private void send(RiskUpdate update) {
        while (!stage.offer(update)) {
            if (stopping) return;
            LockSupport.parkNanos(100_000L);
        }
    }

    private void logNotices() {
        RiskNotice notice;
        while ((notice = stage.pollNotice()) != null) {
            switch (notice) {
                case RiskNotice.Mismatch m -> log.error("Clearing of {} and the risk stage disagree for participant {}:"
                                + " cash {} cleared, {} at the stage's close; position {} cleared, {} at the stage's close."
                                + " Trading continues on the stage's values", m.businessDate(), m.participantId(),
                        m.clearedCash(), m.stageCash(), m.clearedPosition(), m.stagePosition());
                case RiskNotice.Broken b -> log.error("The exposure of participant {} is no longer known (an amount out"
                        + " of range, or an unexpected event): its orders are refused until a restart", b.participantId());
            }
        }
    }

    private void park(long millis) {
        if (!stopping && !refresh) LockSupport.parkNanos(this, millis * 1_000_000L);
    }
}
