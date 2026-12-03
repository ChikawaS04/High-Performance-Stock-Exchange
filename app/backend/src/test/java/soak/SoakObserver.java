package soak;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import event.ExecutionEventType;
import participant.ExecReport;
import participant.ParticipantClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * Read-only observer of a soak run (P22-1). It opens one WebSocket to the venue, never sends a
 * frame, and feeds every BOOK and EXEC frame to the metric calculators, keyed on the venue's own
 * timestamps (a BOOK frame is published after every inbound command and nothing else, so the book
 * is constant between two frames and time weighting by frame timestamps is exact).
 *
 * <p>Every callback runs on the WebSocket's listener, one at a time; the state is read only after
 * {@link #close}, so the methods that touch it are synchronized for visibility, not contention.
 */
public final class SoakObserver implements WebSocket.Listener {

    private final ObjectMapper mapper = new ObjectMapper();
    private final StringBuilder partial = new StringBuilder();

    final StepSeries bidLevels = new StepSeries(0);
    final StepSeries askLevels = new StepSeries(0);
    final StepSeries bidSize = new StepSeries(0);
    final StepSeries askSize = new StepSeries(0);
    final StepSeries bothSides = new StepSeries(0);
    final StepSeries bestBid = new StepSeries(-1);
    final StepSeries bestAsk = new StepSeries(-1);
    final PricePath price;
    final TapePositions tape = new TapePositions();
    final RestingByOwner resting = new RestingByOwner();

    private long[] frameTimes = new long[1024];
    private int[] frameBytes = new int[1024];
    private int frames;
    private long lastBookTs = Long.MIN_VALUE;
    private long lastExecTs = Long.MIN_VALUE;
    private long clamped;
    private long formedNanos = -1;
    private long expectedSeq = -1;
    private long seqGaps;
    private long badFrames;
    private volatile boolean closing;
    private volatile boolean dropped;
    private WebSocket socket;

    public SoakObserver(long openUnits) {
        this.price = new PricePath(openUnits);
    }

    /** Connects; returns once the socket is open or throws. */
    public void connect(HttpClient http, URI ws) throws Exception {
        socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                .buildAsync(ws, this).get(15, TimeUnit.SECONDS);
    }

    /** Stops listening; anything after this is not a dropped connection. */
    public void close() {
        closing = true;
        if (socket != null) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "soak done").orTimeout(5, TimeUnit.SECONDS)
                    .exceptionally(t -> null).join();
            socket.abort();
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        partial.append(data);
        if (last) {
            String text = partial.toString();
            partial.setLength(0);
            onFrame(text);
        }
        ws.request(1);
        return null;
    }

    @Override
    public void onError(WebSocket ws, Throwable error) {
        if (!closing) dropped = true;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
        if (!closing) dropped = true;
        return null;
    }

    synchronized void onFrame(String text) {
        JsonNode n;
        try {
            n = mapper.readTree(text);
        } catch (Exception e) {
            badFrames++;
            return;
        }
        switch (n.path("type").asText()) {
            case "BOOK" -> onBook(n, text.getBytes(StandardCharsets.UTF_8).length);
            case "EXEC" -> onExec(n);
            default -> { }
        }
    }

    private void onBook(JsonNode n, int bytes) {
        long t = n.path("timestamp").asLong();
        if (t < lastBookTs) {
            clamped++;
            t = lastBookTs;
        }
        lastBookTs = t;
        long bb = n.path("bestBid").asLong(-1);
        long ba = n.path("bestAsk").asLong(-1);
        JsonNode bids = n.path("bids");
        JsonNode asks = n.path("asks");
        bidLevels.set(t, bids.size());
        askLevels.set(t, asks.size());
        bidSize.set(t, sum(bids));
        askSize.set(t, sum(asks));
        bestBid.set(t, bb);
        bestAsk.set(t, ba);
        boolean both = bids.size() > 0 && asks.size() > 0;
        bothSides.set(t, both ? 1 : 0);
        if (both && formedNanos < 0) {
            formedNanos = t;
        }
        if (frames == frameTimes.length) {
            frameTimes = Arrays.copyOf(frameTimes, frames * 2);
            frameBytes = Arrays.copyOf(frameBytes, frames * 2);
        }
        frameTimes[frames] = t;
        frameBytes[frames] = bytes;
        frames++;
    }

    private static long sum(JsonNode levels) {
        long s = 0;
        for (JsonNode l : levels) s += l.path(1).asLong();
        return s;
    }

    private void onExec(JsonNode n) {
        long seq = n.path("seq").asLong(-1);
        if (seq < 1) {
            return;   // a seq-less refusal (disk guard): not part of the tape
        }
        if (expectedSeq > 0 && seq != expectedSeq) {
            seqGaps++;
        }
        expectedSeq = seq + 1;
        ExecReport r;
        try {
            r = ParticipantClient.parseExec(n);
        } catch (IllegalArgumentException e) {
            badFrames++;
            return;
        }
        long t = r.timestamp();
        if (t < lastExecTs) {
            clamped++;
            t = lastExecTs;
        }
        lastExecTs = t;
        ExecutionEventType type = r.execType();
        if (ParticipantClient.isFill(type)) {
            tape.onFill(seq, t, r.filledQuantity(), r.side(), r.aggressorOrderId(), r.passiveOrderId());
            resting.onFill(t, r.aggressorOrderId(), r.remainingQuantity(), r.passiveOrderId(), r.filledQuantity());
            price.onTrade(t, r.priceUnits());
        } else if (type == ExecutionEventType.ORDER_ACCEPTED) {
            resting.onAccepted(t, r.orderId(), r.remainingQuantity());
        } else if (type == ExecutionEventType.ORDER_CANCELLED || type == ExecutionEventType.ORDER_EXPIRED
                || type == ExecutionEventType.ORDER_REJECTED) {
            resting.onGone(t, r.orderId());
        }
    }

    // --- read after close ------------------------------------------------------------------

    synchronized long formedNanos() { return formedNanos; }
    synchronized long seqGaps() { return seqGaps; }
    synchronized long badFrames() { return badFrames; }
    synchronized long clamped() { return clamped; }
    boolean dropped() { return dropped; }

    /** BOOK frames with a timestamp in {@code [start, end)}: count, bytes mean, p95 and max. */
    synchronized FrameStats frames(long start, long end) {
        int[] in = new int[frames];
        int k = 0;
        for (int i = 0; i < frames; i++) {
            if (frameTimes[i] >= start && frameTimes[i] < end) in[k++] = frameBytes[i];
        }
        int[] b = Arrays.copyOf(in, k);
        Arrays.sort(b);
        long total = 0;
        for (int x : b) total += x;
        return new FrameStats(k, total, k == 0 ? 0 : b[(int) Math.floor(0.95 * (k - 1))], k == 0 ? 0 : b[k - 1]);
    }

    record FrameStats(int count, long totalBytes, int p95Bytes, int maxBytes) {
        double meanBytes() {
            return count == 0 ? 0 : (double) totalBytes / count;
        }
    }
}
