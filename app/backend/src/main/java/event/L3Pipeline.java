package event;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.RingBuffer;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The L3 ring (P23-2, the third outbound ring): {@link L3Event}s from the matching engine to the L3
 * book builder, on one consumer thread, {@value #THREAD_NAME}.
 *
 * <p><b>Why a poller, not the Disruptor DSL.</b> A batch event processor calls its handler only when an
 * event arrives, so a subscribe request queued by a Netty thread would never be served in a quiet venue.
 * Here one loop polls the ring and then gives the consumer a pass ({@link Consumer#onPass}) on every
 * iteration, busy or idle, and idles with a backoff (spin, yield, then park up to 1 ms) when both found
 * nothing.
 *
 * <p><b>Producer side.</b> Single producer ({@code MatchingEngineHandler} on the engine thread). The wait
 * strategy is {@link BusySpinWaitStrategy}, whose signal is a no-op, so the engine takes no lock per L3
 * publish; the poller never waits through the strategy. A full ring makes the engine wait in
 * {@code next()} for the builder; nothing is dropped, because the L3 sequence is gap-free (P23-0
 * decision 7). The builder never blocks (its socket writes are asynchronous), so the wait is bounded by
 * its processing.
 *
 * <p><b>Ring size {@value #RING_SIZE}.</b> At the bots' depth a sweep of 45 levels is under 300 events
 * and the start-up image about 130 ADDs (P23-0 F4). An iceberg with a small tip can produce any number
 * of events in one command; past the ring the engine waits, as it does on the outbound ring.
 *
 * <p>Start before the engine replays, so the image at {@code endReplay} always has a consumer.
 */
public final class L3Pipeline {

    private static final Logger log = LoggerFactory.getLogger(L3Pipeline.class);

    public static final int RING_SIZE = 8192;
    public static final String THREAD_NAME = "l3-builder";
    private static final long JOIN_TIMEOUT_MS = 5_000L;

    /** The single consumer: called on {@value #THREAD_NAME} only. */
    public interface Consumer {
        /** One event, in ring order. Must not throw (an exception is logged and the event is skipped). */
        void onL3Event(L3Event event, long sequence);

        /**
         * Called once per loop iteration after the ring was polled, with {@link System#nanoTime()}.
         * Serves queued requests and timed checks; returns the work done (0 lets the loop idle).
         */
        int onPass(long nowNanos);
    }

    private final RingBuffer<L3Event> ringBuffer;
    private final EventPoller<L3Event> poller;
    private final Consumer consumer;
    private final EventPoller.Handler<L3Event> handler;
    private volatile boolean running;
    private Thread thread;

    public L3Pipeline(Consumer consumer) {
        this(consumer, RING_SIZE);
    }

    /** With a ring size (a power of two); tests use a small one. */
    public L3Pipeline(Consumer consumer, int ringSize) {
        this.consumer = consumer;
        this.ringBuffer = RingBuffer.createSingleProducer(new L3EventFactory(), ringSize, new BusySpinWaitStrategy());
        this.poller = ringBuffer.newPoller();
        ringBuffer.addGatingSequences(poller.getSequence());
        this.handler = (event, sequence, endOfBatch) -> {
            try {
                consumer.onL3Event(event, sequence);
            } catch (RuntimeException e) {
                log.error("L3 consumer failed on event seq {}; skipped", sequence, e);
            }
            return true;
        };
    }

    public RingBuffer<L3Event> getRingBuffer() {
        return ringBuffer;
    }

    public synchronized void start() {
        if (thread != null) throw new IllegalStateException("already started");
        running = true;
        thread = new Thread(this::run, THREAD_NAME);
        thread.setDaemon(true);
        thread.start();
    }

    private void run() {
        IdleStrategy idle = new BackoffIdleStrategy(10, 10, 1_000L, 1_000_000L);
        while (running) {
            int work = 0;
            try {
                if (poller.poll(handler) == EventPoller.PollState.PROCESSING) {
                    work++;
                }
                work += consumer.onPass(System.nanoTime());
            } catch (Exception e) {
                log.error("L3 builder loop failed; continuing", e);
            }
            idle.idle(work);
        }
    }

    /** True once the consumer has taken every published event. */
    public boolean isDrained() {
        return poller.getSequence().get() >= ringBuffer.getCursor();
    }

    /** True while the consumer thread runs. */
    synchronized boolean threadAlive() {
        return thread != null && thread.isAlive();
    }

    /** Stops the consumer thread, waiting up to 5 s. Safe to call when never started. */
    public synchronized void halt() {
        running = false;
        Thread t = thread;
        if (t == null) return;
        try {
            t.join(JOIN_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            log.warn("{} did not stop within {} ms", THREAD_NAME, JOIN_TIMEOUT_MS);
        }
    }
}
