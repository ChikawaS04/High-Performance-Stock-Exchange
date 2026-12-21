package risk;

import event.ExecutionEvent;

import java.util.function.Consumer;

/**
 * The engine's events this process did not publish itself (P24-6): those of earlier runs, read back from the outbound
 * recording. The rebuild of exposure at start-up reads the fills since the last cleared close from here; every event
 * above {@link #throughSeq()} reaches the risk stage on the outbound ring. The two together are every event once.
 */
public interface ExposureHistory {

    /** Thrown when the recording cannot give every event asked for: it starts too late, or a seq is missing. */
    final class Gap extends RuntimeException {
        public Gap(String message) {
            super(message);
        }
    }

    /** The last outbound seq recorded when this run opened the recording (L): the scan's end. */
    long throughSeq();

    /** The highest outbound seq published so far, ring included. Any thread. */
    long publishedSeq();

    /** The outbound recording's id and start time, as the Reporter's checkpoint names them. */
    long outboundRecordingId();

    long outboundRecordingTs();

    /**
     * Hands every recorded event with seq in {@code (afterSeq, throughSeq()]} to {@code visitor}, in seq order, in
     * one reused instance. Nothing when {@code afterSeq >= throughSeq()}. One thread at a time; never the stage's.
     *
     * @throws Gap if any of them is not in the recording
     */
    void scan(long afterSeq, Consumer<ExecutionEvent> visitor);
}
