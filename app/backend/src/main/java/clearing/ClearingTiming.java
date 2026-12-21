package clearing;

/**
 * Clearing's bounds. Injectable, so tests run the failure paths with short delays.
 *
 * @param pollIntervalMs     longest wait between checks when nobody wakes the thread
 * @param backoffMinMs       first delay after a failure; doubles per failure in a row
 * @param backoffMaxMs       longest delay after a failure
 * @param errorLogIntervalMs at most one ERROR per this interval while failing
 * @param stopTimeoutMs      how long {@link Clearing#stop()} waits for the thread
 * @param ledgerLockTimeoutMs how long a run waits for the ledger lock (P24-6) before it fails with SQLState 55P03
 *                           and backs off like any transient failure
 */
public record ClearingTiming(long pollIntervalMs, long backoffMinMs, long backoffMaxMs, long errorLogIntervalMs,
                             long stopTimeoutMs, long ledgerLockTimeoutMs) {

    public static final ClearingTiming PRODUCTION = new ClearingTiming(5_000L, 250L, 30_000L, 60_000L, 5_000L,
            ClearingStore.DEFAULT_LEDGER_LOCK_TIMEOUT_MS);

    /** With the default ledger lock timeout. */
    public ClearingTiming(long pollIntervalMs, long backoffMinMs, long backoffMaxMs, long errorLogIntervalMs,
                          long stopTimeoutMs) {
        this(pollIntervalMs, backoffMinMs, backoffMaxMs, errorLogIntervalMs, stopTimeoutMs,
                ClearingStore.DEFAULT_LEDGER_LOCK_TIMEOUT_MS);
    }
}
