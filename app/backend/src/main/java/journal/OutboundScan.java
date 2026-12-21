package journal;

import codec.ExecutionEventCodec;
import event.ExecutionEvent;
import io.aeron.Image;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.logbuffer.ControlledFragmentHandler;
import recovery.RestoredSnapshot;
import recovery.SnapshotStore;
import risk.ExposureHistory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Reads the outbound recording back for the risk stage's rebuild at start-up (P24-6). Its own Archive client and its
 * own replay stream ({@link Journal#RISK_SCAN_STREAM_ID}), on the risk loader's thread, so it shares nothing with
 * recovery, RESEND or the Reporter. Allocation is fine here: it runs once per start.
 *
 * <p><b>Where it starts.</b> At the outbound position of the newest valid snapshot that was cut at or below the seq
 * asked for, on this recording and inside what retention kept: a snapshot's position is a recorded position, so a
 * message boundary, and at most the position just after its last seq. Without one, at the recording's start. Events
 * at or below the seq asked for are read and skipped.
 *
 * <p><b>Waiting.</b> It yields instead of sleeping between empty polls: a one-day scan took 3.2 to 3.7 s with
 * {@link JournalReader}'s 1 ms sleeps and 1.4 to 1.8 s yielding (S6 measurement). It stops at the event carrying
 * {@link #throughSeq()}; a stall of {@link Journal#AWAIT_TIMEOUT_MS} with no message fails it.
 *
 * <p><b>Gaps.</b> Every seq above the one asked for must follow the one before it, from that seq plus one to
 * {@link #throughSeq()}. Anything else is an {@link ExposureHistory.Gap}: a recording that retention cut above it,
 * or one that does not belong to this venue's history.
 */
public final class OutboundScan implements ExposureHistory {

    private static final int FRAGMENT_LIMIT = 4_096;

    private final Journal journal;
    private final long recordingId;
    private final long recordingTs;
    private final long throughSeq;
    private final LongSupplier publishedSeq;
    private final Path snapshotDir;

    OutboundScan(Journal journal, long recordingId, long recordingTs, long throughSeq, LongSupplier publishedSeq,
                 Path snapshotDir) {
        this.journal = journal;
        this.recordingId = recordingId;
        this.recordingTs = recordingTs;
        this.throughSeq = throughSeq;
        this.publishedSeq = publishedSeq;
        this.snapshotDir = snapshotDir;
    }

    @Override
    public long throughSeq() {
        return throughSeq;
    }

    @Override
    public long publishedSeq() {
        return publishedSeq.getAsLong();
    }

    @Override
    public long outboundRecordingId() {
        return recordingId;
    }

    @Override
    public long outboundRecordingTs() {
        return recordingTs;
    }

    @Override
    public void scan(long afterSeq, Consumer<ExecutionEvent> visitor) {
        if (afterSeq >= throughSeq) return;
        try (AeronArchive client = journal.connectArchiveClient()) {
            long start = client.getStartPosition(recordingId);
            long end = client.getMaxRecordedPosition(recordingId);
            long from = startPosition(afterSeq, start);
            read(client, from, end, afterSeq, visitor);
        }
    }

    /** The newest snapshot position at or below {@code afterSeq} that this recording still holds, else its start. */
    private long startPosition(long afterSeq, long recordingStart) {
        try {
            for (RestoredSnapshot s : new SnapshotStore(snapshotDir).listValid()) {   // newest first
                if (s.outboundRecordingId() == recordingId && s.outboundLastSeq() <= afterSeq
                        && s.outboundPosition() >= recordingStart) {
                    return s.outboundPosition();
                }
            }
        } catch (IOException e) {
            // Unreadable snapshots only cost time: the whole recording is read instead.
        }
        return recordingStart;
    }

    private void read(AeronArchive client, long from, long end, long afterSeq, Consumer<ExecutionEvent> visitor) {
        if (end <= from) {
            throw new Gap("The outbound recording holds nothing from position " + from + ", but seqs " + (afterSeq + 1)
                    + " to " + throughSeq + " are needed");
        }
        ExecutionEventCodec codec = new ExecutionEventCodec();
        ExecutionEvent event = new ExecutionEvent();
        long[] last = {-1L};   // the last seq read
        boolean[] done = {false};
        RuntimeException[] failure = {null};
        ControlledFragmentHandler handler = (buffer, offset, length, header) -> {
            try {
                codec.decode(buffer, offset, event);
                long seq = event.seq;
                if (seq > afterSeq) {
                    long expected = last[0] < 0L ? afterSeq + 1L : last[0] + 1L;
                    if (seq != expected) {
                        throw new Gap("The outbound recording goes from seq " + (last[0] < 0L ? "(its start)" : last[0])
                                + " to " + seq + ", but every seq from " + (afterSeq + 1) + " to " + throughSeq
                                + " is needed (position " + header.position() + ")");
                    }
                    visitor.accept(event);
                }
                last[0] = seq;
                if (seq >= throughSeq) {
                    done[0] = true;
                    return ControlledFragmentHandler.Action.BREAK;
                }
                return ControlledFragmentHandler.Action.CONTINUE;
            } catch (RuntimeException e) {
                failure[0] = e;
                return ControlledFragmentHandler.Action.ABORT;
            }
        };
        long deadline = System.currentTimeMillis() + Journal.AWAIT_TIMEOUT_MS;
        try (Subscription subscription = client.replay(recordingId, from, end - from, Journal.IPC_CHANNEL,
                Journal.RISK_SCAN_STREAM_ID)) {
            Image image = null;
            while (!done[0]) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("The scan of outbound recording " + recordingId + " stalled at"
                            + " position " + (image == null ? from : image.position()));
                }
                if (image == null) {
                    if (subscription.imageCount() > 0) image = subscription.imageAtIndex(0);
                    else Thread.yield();
                    continue;
                }
                int fragments = image.controlledPoll(handler, FRAGMENT_LIMIT);
                if (failure[0] != null) throw failure[0];
                if (done[0]) break;
                if (fragments > 0) {
                    deadline = System.currentTimeMillis() + Journal.AWAIT_TIMEOUT_MS;
                } else if (image.position() >= end || image.isClosed()) {
                    throw new Gap("The outbound recording ends at seq " + last[0] + " (position " + image.position()
                            + "), short of seq " + throughSeq);
                } else {
                    Thread.yield();
                }
            }
        }
    }
}
