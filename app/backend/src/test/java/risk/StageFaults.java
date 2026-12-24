package risk;

import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.RingBuffer;

import java.lang.reflect.Field;

/** Makes the stage fail on requests, and tells how far it is, for tests in other packages (P24-7a-2, amendment e). */
public final class StageFaults {

    private StageFaults() {
    }

    /** Every hold and status fails before it changes anything, until {@link #none}. */
    public static void early(RiskStage stage) {
        stage.seam((request, changed) -> {
            if (!changed && (request instanceof StageRequest.Hold || request instanceof StageRequest.Status)) {
                throw new IllegalStateException("injected");
            }
        });
    }

    public static void none(RiskStage stage) {
        stage.seam(null);
    }

    public static boolean halted(RiskStage stage, long participantId) {
        for (long id : stage.halted()) if (id == participantId) return true;
        return false;
    }

    /**
     * The seq of the last command the stage put on the inbound ring. Right only when it is drained
     * ({@link RiskStage#isDrained} reads what the stage wrote after it). The journal may not have it yet.
     */
    public static long forwardedSeq(RiskStage stage) {
        return (long) field(stage, "lastSeq");
    }

    /** The stage has seen every event published so far. */
    public static boolean sawEveryEvent(RiskStage stage) {
        return ((EventPoller<?>) field(stage, "outboundPoller")).getSequence().get()
                >= ((RingBuffer<?>) field(stage, "outbound")).getCursor();
    }

    private static Object field(RiskStage stage, String name) {
        try {
            Field f = RiskStage.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(stage);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
