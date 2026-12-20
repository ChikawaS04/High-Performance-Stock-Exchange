package net;

import org.junit.jupiter.api.Test;
import risk.RiskReason;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The log budget of refused orders (P24-5, SRS 5.4). */
class RefusalLogTest {

    @Test
    void oneMinuteLogsAHundredAndTheNextSaysWhatWasLeftOut() {
        AtomicLong now = new AtomicLong(5L);
        RefusalLog log = new RefusalLog(now::get);
        int written = 0;
        for (int i = 0; i < 350; i++) if (log.take()) written++;
        assertEquals(RefusalLog.LINES_PER_MINUTE, written);
        assertEquals(250L, log.suppressed());
        now.addAndGet(60_000_000_000L);
        log.refused(1L, 1_001L, RiskReason.PRICE_COLLAR);
        assertEquals(0L, log.suppressed());
        for (int i = 1; i < RefusalLog.LINES_PER_MINUTE; i++) log.take();
        assertEquals(0L, log.suppressed());
        log.take();
        assertEquals(1L, log.suppressed());
    }
}
