package risk;

import config.ExchangeConfig;
import db.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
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
 * <p><b>The rebuild (P24-6).</b> The first read rebuilds every account from its base: the newest COMPLETE clearing
 * run whose close is in the journal (close seq at or below L, the outbound recording's end when this run opened it).
 * <ul>
 *   <li>The wallet is the newest opening row dated at or before the base's next business date, plus every ledger
 *       entry but CLEARING dated from that date on. Without a base, the newest row at or before the first cleared date
 *       (or today), plus the entries from that row's date.</li>
 *   <li>The fills are those in the outbound recording above the base's close and up to L ({@link ExposureRebuild}),
 *       plus those the stage reads on the ring above L. CLEARING entries dated after the base are those fills again,
 *       so none is counted.</li>
 *   <li>Each account goes to the stage as one {@link RiskUpdate.Open} (wallet without entries, and its value at each
 *       close the recording crosses), then one {@link RiskUpdate.Ledger} per entry, which also corrects every close
 *       from its date on. Clearing's results are compared only for dates after the base.</li>
 * </ul>
 * Until an account's Open is applied, its NEWs are refused (RISK_UNAVAILABLE); the state is LOADING with reason
 * REBUILDING. The rebuild is refused, and retried every poll, with state UNAVAILABLE and a reason, when the recording
 * cannot give every fill since the base (JOURNAL_GAP), when a COMPLETE run closed above what this venue has published
 * (CLEARING_AHEAD), or when the Reporter's checkpoint names another outbound recording (JOURNAL_MISMATCH).
 *
 * <p><b>A wallet is read once.</b> After that only new entries move it, each once, and its fills, which the stage
 * sees itself. A later opening row is never loaded over it: clearing's result for a date is sent to be compared with
 * what the stage had at that date's close.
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
    /** While the accounts are being rebuilt at start-up (P24-6). */
    public static final String REBUILDING = "REBUILDING";
    public static final String JOURNAL_GAP = "JOURNAL_GAP";
    public static final String CLEARING_AHEAD = "CLEARING_AHEAD";
    public static final String JOURNAL_MISMATCH = "JOURNAL_MISMATCH";

    static final long POLL_MS = 5_000L;
    /** While the first session has not opened there is nothing to load against yet. */
    private static final long WAIT_FOR_SESSION_MS = 50L;
    private static final long MAX_BACKOFF_MS = 30_000L;
    private static final long STOP_TIMEOUT_MS = 5_000L;

    private static final Logger log = LoggerFactory.getLogger(RiskLoader.class);

    /** The rebuild cannot be made from this database and journal; retried on the next poll. */
    private static final class Refused extends Exception {
        final String reason;

        Refused(String reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    private final ConnectionSource connections;
    private final String symbol;
    private final RiskStage stage;
    private final ExposureHistory history;
    private final LongSupplier clock;
    private final long pollMs;
    private final Thread thread;

    private volatile boolean stopping;
    private volatile boolean refresh;
    private volatile String state = "LOADING";
    private volatile String reason = REBUILDING;
    private volatile long loadedTs = -1L;
    private volatile long rebuildNanos = -1L;

    // Loader thread only.
    private final Map<Long, RiskStore.Account> known = new HashMap<>();
    /** The date entries are counted from, per account: every entry dated before it is already inside its wallet. */
    private final Map<Long, Integer> openedFrom = new HashMap<>();
    /** Entry ids already counted, with their dates. */
    private final Map<Long, Integer> seen = new HashMap<>();
    private final Set<Long> disabled = new HashSet<>();
    private long lastClose = -1L;
    /** The status row last sent, per participant whose status was ever looked up (P24-7a-2). */
    private final Map<Long, Long> statusSent = new HashMap<>();
    /** Withdrawals dated after the open session that are held, by entry id. */
    private final Set<Long> dated = new HashSet<>();
    /** The newest cleared date of the last read: entries are looked for from here on. */
    private int since;
    private boolean started;
    /** The rebuild's base, fixed by the first read that succeeds. */
    private RiskStore.Run base;
    private boolean based;
    private ExposureRebuild scanned;

    /**
     * @param history the outbound recording to rebuild from, or null for none: then the database alone is the truth,
     *                as for a venue that starts on an empty journal
     */
    RiskLoader(ConnectionSource connections, String symbol, RiskStage stage, ExposureHistory history, LongSupplier clock,
               long pollMs) {
        this.connections = connections;
        this.symbol = symbol;
        this.stage = stage;
        this.history = history;
        this.clock = clock;
        this.pollMs = pollMs;
        this.thread = new Thread(this::run, THREAD_NAME);
        this.thread.setDaemon(true);
    }

    RiskLoader(ConnectionSource connections, String symbol, RiskStage stage, LongSupplier clock, long pollMs) {
        this(connections, symbol, stage, null, clock, pollMs);
    }

    /** The venue's loader, not yet started, or null when sign-in is not enforced, so there is nothing to load for. */
    public static RiskLoader forVenue(ExchangeConfig config, RiskStage stage, ExposureHistory history, LongSupplier clock) {
        if (!config.authSettings().enforced()) {
            log.info("Risk accounts off: sign-in is not enforced, so every order is the house's");
            return null;
        }
        return new RiskLoader(Database.from(config)::connect, config.sessionSymbol(), stage, history, clock, POLL_MS);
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

    /** LOADING, READY, STALE or UNAVAILABLE. Any thread. */
    String state() {
        return state;
    }

    /** Why the state is LOADING (REBUILDING) or UNAVAILABLE; null once READY. Any thread. */
    String reason() {
        return reason;
    }

    long loadedTs() {
        return loadedTs;
    }

    /** How long the rebuild took, from the first read to the last update queued, in nanos; -1 before it is done. */
    public long rebuildNanos() {
        return rebuildNanos;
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
                    try {
                        load(store, connection);
                    } catch (Refused r) {
                        connection.rollback();
                        if (!r.reason.equals(reason) || !"UNAVAILABLE".equals(state)) {
                            log.error("External orders are refused ({}): the risk accounts cannot be rebuilt: {}."
                                    + " Retrying every {} ms", r.reason, r.getMessage(), pollMs);
                        }
                        reason = r.reason;
                        state = "UNAVAILABLE";
                        park(pollMs);
                        continue;
                    }
                    if (stopping) return;
                    loadedTs = clock.getAsLong();
                    if (!"READY".equals(state)) log.info("Risk accounts loaded: {} external account(s)", known.size());
                    state = "READY";
                    reason = null;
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
    private void load(RiskStore store, Connection connection) throws SQLException, Refused {
        long began = System.nanoTime();
        int today = stage.sessionDate();
        boolean first = loadedTs < 0;
        if (first) {
            readBase(store);
        }
        // Before the first read: a halt seen here was committed before it, so this read sees that status or a newer one.
        Set<Long> haltedNow = new HashSet<>();
        for (long id : stage.halted()) haltedNow.add(id);
        List<RiskStore.Account> accounts = store.accounts();
        Map<Long, Long> versions = RiskStore.statusVersions(connection, statusesToRead(accounts, haltedNow));
        Map<Long, RiskStore.Wallet> wallets = new HashMap<>();
        for (RiskStore.Account a : accounts) {
            if (!known.containsKey(a.participantId())) {
                wallets.put(a.participantId(), store.wallet(a.accountId(), rowsTo(today), entriesFrom()));
            }
        }
        int complete = store.lastComplete();
        List<RiskStore.Entry> entries = known.isEmpty() ? List.of() : store.entriesSince(since);
        List<RiskStore.Opening> openings = store.openingsAfter(first ? baseDate() : since);
        long[] disabledNow = store.disabledTraders();
        long close = first ? store.lastClose() : lastClose;
        connection.commit();

        if (first) {
            scan();
            if (scanned != null && scanned.lastTrade() > 0L) send(new RiskUpdate.LastTrade(scanned.lastTrade()));
        }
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
        for (RiskStore.Entry e : entries) {
            if (known.containsKey(e.participantId()) && e.businessDate() > today) holdDated(e);
            if (!known.containsKey(e.participantId()) || e.businessDate() > today
                    || e.businessDate() < openedFrom.get(e.participantId()) || seen.putIfAbsent(e.entryId(), e.businessDate()) != null || e.clearing()) {
                continue;
            }
            apply(e);
        }
        for (RiskStore.Account a : accounts) {
            RiskStore.Account before = known.put(a.participantId(), a);
            if (before == null) {
                open(a, wallets.get(a.participantId()), today);
            } else if (!before.equals(a)) {
                send(new RiskUpdate.Change(a.participantId(), a.active(), a.limits()));
            }
            Long version = versions.get(a.participantId());
            if (version != null && (haltedNow.contains(a.participantId()) == a.active()
                    || !version.equals(statusSent.put(a.participantId(), version)))) {
                send(new RiskUpdate.Status(a.participantId(), version, !a.active()));
            }
        }
        // After the Opens: a date cleared while the rebuild ran was closed on the ring, so the stage has its close.
        for (RiskStore.Opening o : openings) {
            if (known.containsKey(o.participantId())) {
                send(new RiskUpdate.Cleared(o.participantId(), o.businessDate(), o.cash(), o.position()));
            }
        }
        since = Math.max(complete, baseDate());
        int from = since;
        seen.values().removeIf(date -> date < from);
        if (first) {
            rebuildNanos = System.nanoTime() - began;
            log.info("Risk accounts rebuilt in {} ms from {}: {} event(s) and {} fill(s) read from the journal",
                    rebuildNanos / 1_000_000L, base == null ? "no cleared date" : "the close of " + base.businessDate()
                            + " (outbound seq " + base.closeSeq() + ")",
                    scanned == null ? 0 : scanned.events(), scanned == null ? 0 : scanned.fills());
        }
    }

    /** The first read: the base, and whether this database and this journal belong together. */
    private void readBase(RiskStore store) throws SQLException, Refused {
        long through = history == null ? Long.MAX_VALUE : history.throughSeq();
        RiskStore.Run run = store.base(through);
        int firstComplete = store.firstComplete();
        if (history != null) {
            long lastCompleteSeq = store.lastCompleteSeq();
            long published = history.publishedSeq();
            if (lastCompleteSeq > published) {
                throw new Refused(CLEARING_AHEAD, "a COMPLETE clearing run closed at outbound seq " + lastCompleteSeq
                        + ", but this venue has published only up to " + published + ": the database belongs to a"
                        + " longer history than this journal");
            }
            RiskStore.RecordingIdentity named = store.checkpointRecording();
            if (named != null && (named.recordingId() != history.outboundRecordingId()
                    || named.recordingTs() != history.outboundRecordingTs())) {
                throw new Refused(JOURNAL_MISMATCH, "the Reporter's checkpoint names outbound recording "
                        + named.recordingId() + " started at " + named.recordingTs() + ", but this journal's is "
                        + history.outboundRecordingId() + " started at " + history.outboundRecordingTs());
            }
        }
        if (based && !java.util.Objects.equals(run, base)) scanned = null;   // a run completed since: read again
        base = run;
        based = true;
        firstCompleteDate = firstComplete;
    }

    /** Whose status row this read needs: not ACTIVE, halted in the stage, or changed. None on a quiet day. */
    private List<Long> statusesToRead(List<RiskStore.Account> accounts, Set<Long> haltedNow) {
        List<Long> out = new ArrayList<>();
        for (RiskStore.Account a : accounts) {
            RiskStore.Account before = known.get(a.participantId());
            if (!a.active() || haltedNow.contains(a.participantId()) || before != null && !before.active()) {
                out.add(a.participantId());
            }
        }
        return out;
    }

    private void apply(RiskStore.Entry e) {
        dated.remove(e.entryId());
        send(new RiskUpdate.Ledger(e.participantId(), e.businessDate(), e.cashDelta(), e.quantityDelta(), e.requestId()));
    }

    /**
     * A withdrawal of a later date: held until that date opens (P24-7a-2, F3). The hold its request took is gone
     * after a restart, and without one the amount could be spent or withdrawn again. A deposit just waits.
     */
    private void holdDated(RiskStore.Entry e) {
        if (e.clearing() || e.requestId() == null || e.cashDelta() >= 0L && e.quantityDelta() >= 0L) return;
        if (!dated.add(e.entryId())) return;
        send(new RiskUpdate.Dated(e.participantId(), e.requestId(), Math.max(0L, -e.cashDelta()),
                Math.max(0L, -e.quantityDelta())));
    }

    private int firstCompleteDate;

    /** The base's cleared date, or 0 without one. */
    private int baseDate() {
        return base == null ? 0 : base.businessDate();
    }

    /** Opening rows are read at or before this date: the base's next date, or the first cleared date, or today. */
    private int rowsTo(int today) {
        if (base != null) return base.nextBusinessDate();
        return firstCompleteDate > 0 ? firstCompleteDate : today;
    }

    /** Entries are counted from the base's next date; without a base, from each wallet's own row date (0). */
    private int entriesFrom() {
        return base == null ? 0 : base.nextBusinessDate();
    }

    /** Reads the fills since the base from the journal, once. */
    private void scan() throws Refused {
        if (history == null || scanned != null) return;
        ExposureRebuild rebuild = new ExposureRebuild(base == null ? 0L : base.closeSeq(), history.throughSeq());
        try {
            history.scan(rebuild.afterSeq, rebuild::onEvent);
        } catch (ExposureHistory.Gap gap) {
            throw new Refused(JOURNAL_GAP, gap.getMessage() + " (the base is " + (base == null ? "no cleared date"
                    : "the close of " + base.businessDate() + " at outbound seq " + base.closeSeq()) + ")");
        }
        scanned = rebuild;
    }

    private void open(RiskStore.Account a, RiskStore.Wallet w, int today) {
        openedFrom.put(a.participantId(), w.from());
        long cash = w.cash();
        long position = w.position();
        int[] dates = new int[0];
        long[] cashes = new long[0];
        long[] positions = new long[0];
        try {
            if (scanned != null) {
                ExposureRebuild.Moves m = scanned.of(a.participantId());
                if (m.broken) throw new ArithmeticException("out of range");
                List<Integer> closes = scanned.closeDates();
                dates = new int[closes.size()];
                cashes = new long[closes.size()];
                positions = new long[closes.size()];
                for (int i = 0; i < closes.size(); i++) {
                    dates[i] = closes.get(i);
                    cashes[i] = Math.addExact(cash, m.atClose.get(i)[0]);
                    positions[i] = Math.addExact(position, m.atClose.get(i)[1]);
                }
                cash = Math.addExact(cash, m.cash);
                position = Math.addExact(position, m.position);
            }
        } catch (ArithmeticException e) {
            cash = Long.MAX_VALUE;   // out of range: the stage marks the account broken and refuses its orders
        }
        send(new RiskUpdate.Open(a.participantId(), a.active(), a.limits(), cash, position, dates, cashes, positions));
        for (RiskStore.Entry e : w.entries()) {
            if (e.businessDate() > today) {
                holdDated(e);
                continue;
            }
            seen.put(e.entryId(), e.businessDate());
            apply(e);
        }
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
