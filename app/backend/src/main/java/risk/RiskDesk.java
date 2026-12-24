package risk;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * How an admin action asks the risk stage something (P24-7a-2): it queues a request and waits at most
 * {@value #WAIT_MS} ms for the answer. Never on an event loop or on the stage's thread. The caller may hold a
 * participant's row lock while it waits, never a lock on {@code ledger_entry}.
 */
public final class RiskDesk {

    public static final long WAIT_MS = 2_000L;

    /** No answer: {@code BUSY} (nothing was queued) or {@code STAGE_TIMEOUT} (it is queued and will be handled). */
    public static final class Unavailable extends RuntimeException {
        Unavailable(String code) {
            super(code, null, false, false);
        }
    }

    /** Where live values come from. */
    public enum Source {
        /** The stage, whose accounts are loaded and up to date. */
        STAGE,
        /** The database: sign-in is not enforced, so no account is loaded and no new external order can arrive. */
        DATABASE,
        /** Nowhere for now: the accounts are being rebuilt, or the database does not answer the loader. */
        NONE
    }

    private final RiskStage stage;
    private final StageSync sync;
    private final boolean enforced;
    private final String symbol;

    public RiskDesk(RiskStage stage, StageSync sync, boolean enforced, String symbol) {
        this.stage = stage;
        this.sync = sync;
        this.enforced = enforced;
        this.symbol = symbol;
    }

    public Source source() {
        if (!enforced) return Source.DATABASE;
        return "READY".equals(stage.state()) ? Source.STAGE : Source.NONE;
    }

    public boolean enforced() {
        return enforced;
    }

    /** The one symbol the stage holds positions in. */
    public String symbol() {
        return symbol;
    }

    /** The audit row that set a participant's status, 0 for none. The caller holds the participant's row lock. */
    public static long statusVersion(Connection c, long participantId) throws SQLException {
        return RiskStore.statusVersions(c, List.of(participantId)).get(participantId);
    }

    /**
     * A committed status. It is never lost: with no room in the queue it is sent again until there is.
     *
     * @return how many orders were cancelled
     * @throws Unavailable STAGE_TIMEOUT when the stage has not answered in time; it will still do it
     */
    public int status(long participantId, long version, boolean halted) {
        StageRequest.Status request = new StageRequest.Status(participantId, version, halted, new CompletableFuture<>());
        tell(request);
        try {
            Integer cancelled = within(request.answer(), WAIT_MS);
            if (cancelled == null) throw new Unavailable("STAGE_TIMEOUT");
            return cancelled;
        } catch (IllegalStateException e) {
            sync.checkStatus(participantId);   // committed, so the stage must come to it
            throw e;
        }
    }

    /** The commit of a status change was not answered. */
    public void statusUnknown(long participantId) {
        sync.checkStatus(participantId);
    }

    public StageRequest.HoldAnswer hold(long participantId, UUID id, long cash, long quantity) {
        return ask(new StageRequest.Hold(participantId, id, cash, quantity, new CompletableFuture<>()));
    }

    /** The withdrawal was not made. Right after a hold that timed out too: requests are handled in order. */
    public void release(UUID id) {
        tell(new StageRequest.Release(id));
    }

    public void holdUnknown(long participantId, UUID id) {
        sync.checkHold(participantId, id);
    }

    public LiveValues live(long participantId) {
        return ask(new StageRequest.Live(participantId, new CompletableFuture<>()));
    }

    public StageRequest.PauseAnswer pauseDemo(UUID id) {
        return ask(new StageRequest.PauseDemo(id, new CompletableFuture<>()));
    }

    /** Ends the pause once {@code entries} have been applied. */
    public void resumeDemo(UUID id, List<UUID> entries) {
        tell(new StageRequest.ResumeDemo(id, List.copyOf(entries)));
    }

    public void demoUnknown(long participantId, UUID id, List<UUID> entries) {
        sync.checkDemo(participantId, id, entries);
    }

    private void tell(StageRequest request) {
        if (!stage.ask(request)) sync.later(request);
    }

    @SuppressWarnings("unchecked")
    private <T> T ask(StageRequest request) {
        if (!stage.ask(request)) throw new Unavailable("BUSY");
        T answer = (T) within(request.answer(), WAIT_MS);
        if (answer == null) throw new Unavailable("STAGE_TIMEOUT");
        return answer;
    }

    /** Null when it did not come in time. @throws IllegalStateException when the stage failed on it */
    static <T> T within(CompletableFuture<T> answer, long ms) {
        try {
            return answer.get(ms, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            throw new IllegalStateException("The risk stage failed on a request and changed nothing", e.getCause());
        }
    }
}
