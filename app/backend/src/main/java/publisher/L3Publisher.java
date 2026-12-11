package publisher;

import event.L3Event;
import event.L3EventType;
import event.L3Pipeline;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelId;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import market.L3Book;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import util.L3Status;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.LongSupplier;

/**
 * The L3 book builder and the L3 channel (P23-2, D6, D7): the single consumer of the L3 ring. It keeps
 * the market-by-order book ({@link L3Book}), assigns the L3 sequence, and serves opted-in WebSocket
 * clients a join snapshot followed by every later event.
 *
 * <p><b>One thread.</b> Everything here runs on {@code l3-builder} ({@link L3Pipeline}): the book, the
 * sequence and the subscriber list have that one writer, and Netty threads never read them. A Netty
 * thread only queues a request ({@link #subscribe}, {@link #unsubscribe}); the builder serves the queue
 * between ring polls ({@link #onPass}).
 *
 * <p><b>The L3 sequence.</b> RESET is seq 1 and empties the book; every later event is the next seq,
 * gap-free, and nothing resets it at the business-date roll (P23-0 decision 3, amendment b). RESET is
 * always the first event and is processed during start-up, before the port binds, so it never reaches a
 * client. A later RESET (none is produced today) would end every subscription with
 * {@code L3_DROPPED RESET}.
 *
 * <p><b>Join consistency (D8).</b> A subscribe served after event N writes the snapshot of the book after
 * N, tagged {@code seq} N, then adds the channel; every later event is written by this same thread.
 * Netty runs writes submitted by one outside thread on the channel's event loop in submission order, so
 * the client receives the snapshot, then N+1, N+2, ... with none lost. A resubscribe may also deliver
 * events at or below N that were queued before it; the client discards those. The snapshot's
 * {@code execSeq}, {@code businessDate} and {@code timestamp} are those of event N. Between an iceberg
 * refresh's EXECUTE and its ADD (same execSeq) the snapshot can differ from the BOOK with that lastSeq;
 * the client's consistency rests on the L3 seq alone.
 *
 * <p><b>Fan-out.</b> Each event is encoded once ({@link L3Frames}) into one buffer, and every subscriber
 * gets a retained duplicate of it. With no subscriber nothing is encoded.
 *
 * <p><b>Slow subscribers (P23-0 F23, review amendment b).</b> A subscriber is checked at every event and
 * on every pass: a closed channel is removed silently; while its snapshot is still being written it is
 * never judged by writability, but a snapshot not written within {@link #SNAPSHOT_FLUSH_NANOS} drops it;
 * after that, a channel continuously not writable for {@link #SLOW_NANOS} loses its subscription with
 * {@code L3_DROPPED SLOW}, and a writable moment resets the clock. BOOK and EXEC share the channel's
 * buffer, so a burst alone never drops a healthy client.
 *
 * <p><b>Failure.</b> If the book and the engine ever diverge (an event the book cannot apply), the
 * channel goes UNAVAILABLE: every subscriber gets {@code L3_DROPPED UNAVAILABLE}, later subscribes get
 * {@code L3_REJECTED UNAVAILABLE}, and the ring is still consumed so the engine is never held. The venue
 * never halts for L3. A RESET would rebuild the book and make it available again.
 *
 * <p>Boundary code (SRS §5.1): allocation per event here is off the engine thread.
 */
public final class L3Publisher implements L3Pipeline.Consumer, L3Status {

    private static final Logger log = LoggerFactory.getLogger(L3Publisher.class);

    /** Continuously not writable for this long drops the subscription (2 s). */
    public static final long SLOW_NANOS = 2_000_000_000L;
    /** A snapshot not written to the socket within this time drops the subscription (10 s). */
    public static final long SNAPSHOT_FLUSH_NANOS = 10_000_000_000L;
    /** The retry hint on {@code L3_REJECTED UNAVAILABLE}. */
    public static final long UNAVAILABLE_RETRY_MS = 2_000L;

    public static final String SLOW = "SLOW";
    public static final String UNAVAILABLE = "UNAVAILABLE";
    public static final String RESET = "RESET";

    private enum Kind { SUBSCRIBE, UNSUBSCRIBE }

    private record Request(Kind kind, Channel channel) { }

    private static final class Subscriber {
        final Channel channel;
        final ChannelFuture snapshotWrite;
        final long subscribedNanos;
        long lastSeqSent;
        long unwritableSinceNanos = -1L;

        Subscriber(Channel channel, ChannelFuture snapshotWrite, long subscribedNanos, long lastSeqSent) {
            this.channel = channel;
            this.snapshotWrite = snapshotWrite;
            this.subscribedNanos = subscribedNanos;
            this.lastSeqSent = lastSeqSent;
        }
    }

    private final LongSupplier nanos;
    private final L3Book book = new L3Book();
    private final L3Frames frames = new L3Frames();
    private final ConcurrentLinkedQueue<Request> requests = new ConcurrentLinkedQueue<>();
    private final LinkedHashMap<ChannelId, Subscriber> subscribers = new LinkedHashMap<>();

    // Builder thread only.
    private long seq;
    private long lastExecSeq;
    private int lastBusinessDate = -1;
    private long lastTimestamp;
    private boolean unavailable;

    // Written by the builder thread, read anywhere (/health, tests).
    private volatile long publishedSeq;
    private volatile int subscriberCount;
    private volatile boolean statusUnavailable;
    private volatile long encodedEvents;
    private volatile long snapshotsServed;
    private volatile long droppedSlow;

    public L3Publisher() {
        this(System::nanoTime);
    }

    /** With the clock the event-time checks read (tests drive it). */
    public L3Publisher(LongSupplier nanos) {
        this.nanos = nanos;
    }

    // --- Netty side: queue only ------------------------------------------------------------

    /** Queues a subscribe (or a resync, if already subscribed). Any thread; never blocks. */
    public void subscribe(Channel channel) {
        requests.add(new Request(Kind.SUBSCRIBE, channel));
    }

    /** Queues an unsubscribe. Any thread; never blocks. */
    public void unsubscribe(Channel channel) {
        requests.add(new Request(Kind.UNSUBSCRIBE, channel));
    }

    // --- builder thread ---------------------------------------------------------------------

    @Override
    public void onL3Event(L3Event e, long sequence) {
        if (e.type == L3EventType.RESET) {
            if (!subscribers.isEmpty()) {
                dropAll(RESET);
            }
            book.clear();
            seq = 1L;
            unavailable = false;
            statusUnavailable = false;
            remember(e);
            return;
        }
        if (unavailable) {
            return;
        }
        try {
            book.apply(e);
        } catch (IllegalStateException divergence) {
            markUnavailable(e, divergence);
            return;
        }
        seq++;
        remember(e);
        if (subscribers.isEmpty()) {
            return;
        }
        checkSubscribers(nanos.getAsLong());
        if (subscribers.isEmpty()) {
            return;
        }
        byte[] bytes = frames.event(e, seq);
        encodedEvents++;
        ByteBuf buf = Unpooled.wrappedBuffer(bytes);
        try {
            for (Subscriber s : subscribers.values()) {
                s.channel.writeAndFlush(new TextWebSocketFrame(buf.retainedDuplicate()));
                s.lastSeqSent = seq;
            }
        } finally {
            buf.release();
        }
    }

    @Override
    public int onPass(long nowNanos) {
        int work = 0;
        Request r;
        while ((r = requests.poll()) != null) {
            work++;
            if (r.kind == Kind.SUBSCRIBE) {
                serveSubscribe(r.channel, nowNanos);
            } else {
                remove(r.channel);
            }
        }
        if (!subscribers.isEmpty()) {
            work += checkSubscribers(nowNanos);
        }
        return work;
    }

    private void serveSubscribe(Channel channel, long nowNanos) {
        remove(channel);
        if (!channel.isActive()) {
            return;
        }
        if (unavailable) {
            write(channel, frames.rejected(UNAVAILABLE, UNAVAILABLE_RETRY_MS));
            return;
        }
        byte[] snapshot = frames.snapshot(book, seq, lastExecSeq, lastBusinessDate, lastTimestamp);
        ChannelFuture written = write(channel, snapshot);
        subscribers.put(channel.id(), new Subscriber(channel, written, nowNanos, seq));
        snapshotsServed++;
        subscriberCount = subscribers.size();
    }

    private void remove(Channel channel) {
        if (subscribers.remove(channel.id()) != null) {
            subscriberCount = subscribers.size();
        }
    }

    /** Removes closed channels and drops slow ones; returns how many were removed. */
    private int checkSubscribers(long nowNanos) {
        int removed = 0;
        Iterator<Subscriber> it = subscribers.values().iterator();
        while (it.hasNext()) {
            Subscriber s = it.next();
            if (!s.channel.isActive()) {
                it.remove();
                removed++;
                continue;
            }
            boolean slow;
            if (!s.snapshotWrite.isDone()) {
                slow = nowNanos - s.subscribedNanos >= SNAPSHOT_FLUSH_NANOS;
            } else if (s.channel.isWritable()) {
                s.unwritableSinceNanos = -1L;
                slow = false;
            } else if (s.unwritableSinceNanos < 0) {
                s.unwritableSinceNanos = nowNanos;
                slow = false;
            } else {
                slow = nowNanos - s.unwritableSinceNanos >= SLOW_NANOS;
            }
            if (slow) {
                it.remove();
                removed++;
                droppedSlow++;
                write(s.channel, frames.dropped(SLOW, s.lastSeqSent));
                log.info("L3 subscriber {} dropped as slow at L3 seq {}", s.channel.remoteAddress(), s.lastSeqSent);
            }
        }
        if (removed > 0) {
            subscriberCount = subscribers.size();
        }
        return removed;
    }

    private void dropAll(String reason) {
        for (Subscriber s : subscribers.values()) {
            if (s.channel.isActive()) {
                write(s.channel, frames.dropped(reason, s.lastSeqSent));
            }
        }
        subscribers.clear();
        subscriberCount = 0;
    }

    private void markUnavailable(L3Event e, IllegalStateException divergence) {
        log.error("L3 book diverged from the engine at {} ref {} (execSeq {}, L3 seq {}): L3 is unavailable"
                + " until the venue restarts; matching is unaffected", e.type, e.ref, e.execSeq, seq, divergence);
        unavailable = true;
        statusUnavailable = true;
        dropAll(UNAVAILABLE);
        book.clear();
    }

    private void remember(L3Event e) {
        lastExecSeq = e.execSeq;
        lastBusinessDate = e.businessDate;
        lastTimestamp = e.timestamp;
        publishedSeq = seq;
    }

    private static ChannelFuture write(Channel channel, byte[] bytes) {
        return channel.writeAndFlush(new TextWebSocketFrame(Unpooled.wrappedBuffer(bytes)));
    }

    // --- status (any thread) ----------------------------------------------------------------

    @Override
    public String state() {
        return statusUnavailable ? UNAVAILABLE : "UP";
    }

    @Override
    public long seq() {
        return publishedSeq;
    }

    @Override
    public int subscribers() {
        return subscriberCount;
    }

    /** Event frames encoded so far: one per event with at least one subscriber, whatever the count. */
    public long encodedEvents() {
        return encodedEvents;
    }

    public long snapshotsServed() {
        return snapshotsServed;
    }

    public long droppedSlow() {
        return droppedSlow;
    }

    /** The builder's book. Builder thread (or a test driving it synchronously) only. */
    L3Book book() {
        return book;
    }
}
