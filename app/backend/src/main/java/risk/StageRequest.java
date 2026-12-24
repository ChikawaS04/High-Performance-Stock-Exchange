package risk;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * What an admin action asks of the stage (P24-7a-2). Queued by any thread, handled in order on the stage's thread
 * between two commands. A request that throws before it has changed anything is answered with that failure and the
 * venue goes on; a failure after a change is a fail-stop, since what the stage holds is no longer known.
 */
public sealed interface StageRequest {

    /** Answered once the request is done; null when nobody waits for it. */
    CompletableFuture<?> answer();

    /**
     * A participant's status, as committed with the audit row {@code version}. Halted: its NEWs are refused and every
     * order it has open is cancelled. An older version than the one held changes nothing.
     */
    record Status(long participantId, long version, boolean halted, CompletableFuture<Integer> answer)
            implements StageRequest { }

    /** Checks a withdrawal against what is free, and holds it, in one step. Positive amounts. */
    record Hold(long participantId, UUID id, long cash, long quantity, CompletableFuture<HoldAnswer> answer)
            implements StageRequest { }

    /** Gives a hold back: its withdrawal was not made. */
    record Release(UUID id) implements StageRequest {
        @Override
        public CompletableFuture<?> answer() {
            return null;
        }
    }

    record Live(long participantId, CompletableFuture<LiveValues> answer) implements StageRequest { }

    /** Refuses the demo's NEWs, cancels its orders and answers with its wallet once nothing of it is open. */
    record PauseDemo(UUID id, CompletableFuture<PauseAnswer> answer) implements StageRequest { }

    /** Ends a pause once every ledger entry named here has been applied; at once when there is none. */
    record ResumeDemo(UUID id, java.util.List<UUID> entries) implements StageRequest {
        @Override
        public CompletableFuture<?> answer() {
            return null;
        }
    }

    enum HoldAnswer {
        HELD,
        /** The same amounts are already held under this id: an earlier attempt whose outcome was not known. */
        ALREADY_HELD,
        /** Another withdrawal is held under this id. */
        ID_REUSED,
        INSUFFICIENT_BUYING_POWER,
        INSUFFICIENT_POSITION,
        /** The account is not loaded, or what it holds is not known. */
        UNAVAILABLE
    }

    /** @param values null unless {@code outcome} is PAUSED */
    record PauseAnswer(Outcome outcome, LiveValues values) {
        public enum Outcome { PAUSED, AWAITING_CLEARING, IN_PROGRESS, UNAVAILABLE }
    }
}
