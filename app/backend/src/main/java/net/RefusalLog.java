package net;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import risk.RiskReason;

import java.util.function.LongSupplier;

/**
 * Logs each refused order once, at most {@value #LINES_PER_MINUTE} lines a minute for the whole server, so a client
 * sending refused orders can never fill the log (SRS 5.4). What was left out is said in one line when the next
 * minute starts. The worker thread only.
 */
final class RefusalLog {

    static final int LINES_PER_MINUTE = 100;
    private static final long MINUTE_NANOS = 60_000_000_000L;
    private static final Logger log = LoggerFactory.getLogger(RefusalLog.class);

    private final LongSupplier nanoTime;
    private long windowStart;
    private int lines;
    private long suppressed;

    RefusalLog() {
        this(System::nanoTime);
    }

    RefusalLog(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.windowStart = nanoTime.getAsLong();
    }

    void refused(long clOrdId, long participantId, RiskReason reason) {
        if (take()) log.info("Refused order {} of participant {}: {}", clOrdId, participantId, reason);
    }

    /** Whether one more line may be written now. */
    boolean take() {
        long now = nanoTime.getAsLong();
        if (now - windowStart >= MINUTE_NANOS) {
            if (suppressed > 0L) log.info("{} refused orders were not logged in the last minute", suppressed);
            windowStart = now;
            lines = 0;
            suppressed = 0L;
        }
        if (lines < LINES_PER_MINUTE) {
            lines++;
            return true;
        }
        suppressed++;
        return false;
    }

    long suppressed() {
        return suppressed;
    }
}
