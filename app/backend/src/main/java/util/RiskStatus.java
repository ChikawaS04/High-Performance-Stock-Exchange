package util;

import java.util.List;

/**
 * What {@code GET /health} reports about the risk stage (P24-5). Any thread; each value is one its own thread
 * publishes.
 */
public interface RiskStatus {

    /**
     * Whether external participants can be checked:
     * <ul>
     *   <li>UNAVAILABLE: every external NEW is refused, for {@link #reason()};</li>
     *   <li>OFF: sign-in is not enforced, so no account is loaded and nobody but the house can trade;</li>
     *   <li>LOADING: no account has been read yet, so external NEWs are refused; after a restart the accounts are
     *       being rebuilt from the journal (reason REBUILDING, P24-6);</li>
     *   <li>READY;</li>
     *   <li>STALE: the database does not answer; orders are checked against the last values read.</li>
     * </ul>
     */
    String state();

    /**
     * Why the state is UNAVAILABLE (P24-6: JOURNAL_GAP, CLEARING_AHEAD or JOURNAL_MISMATCH) or LOADING (REBUILDING),
     * or null.
     */
    String reason();

    /**
     * The halts of participants that are not ACTIVE, sent before the port binds (P24-7a-2): SENT, or PENDING while the
     * database has not answered, when an order such a participant left resting could still fill. Null without a database.
     */
    default String startHalts() {
        return null;
    }

    /** When the accounts were last read, epoch nanos; -1 before the first time. */
    long loadedTs();

    /** External NEWs checked. */
    long checked();

    /** The refusal reasons, in the order of {@link #refused}. */
    List<String> reasons();

    /** Refusals for {@code reasons().get(i)}. */
    long refused(int i);

    /** Commands waiting for the stage now, and the most that ever were. */
    int queueDepth();

    int queueDepthMax();

    /** The most outbound events that ever waited for the stage. */
    int outboundDepthMax();

    /** Accounts whose exposure broke; their orders are refused. */
    int brokenAccounts();

    /**
     * Clearing results that differed from the stage's own close. {@code GET /health} is public, so this names no
     * participant and no amount: those are in the venue's log only.
     */
    ClearingMismatches clearingMismatches();

    /**
     * @param count      accounts and dates that differed since this process started
     * @param newestDate the newest business date with one, or 0 when {@code count} is 0
     */
    record ClearingMismatches(int count, int newestDate) {

        public static final ClearingMismatches NONE = new ClearingMismatches(0, 0);

        public ClearingMismatches plus(int businessDate) {
            return new ClearingMismatches(count + 1, Math.max(newestDate, businessDate));
        }
    }
}
