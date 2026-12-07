package event;

import com.lmax.disruptor.BlockingWaitStrategy;
import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;
import com.lmax.disruptor.WaitStrategy;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Snapshot Disruptor wiring (Phase 4 decision 3): the second outbound buffer,
 * carrying bounded top-N depth snapshots from the matching engine to the depth
 * consumers (WebSocketPublisher BOOK frames, MarketDataService).
 *
 * Single producer — MatchingEngineHandler, the same object on the same thread
 * that produces the execution buffer — so this stays ProducerType.SINGLE and the
 * single-writer principle (SRS §5.2) holds across both outbound rings.
 *
 * Deliberately mirrors OutboundPipeline: same ring size, same wait strategy, same
 * lifecycle surface. BlockingWaitStrategy is the default (P16-2 makes it a setting).
 *
 * P15-4: a consumer exception is logged and that consumer moves on to the next snapshot
 * ({@link LogAndContinueExceptionHandler}), so a failing subscriber can never stall the engine.
 *
 * P16-2: the consumers' wait strategy is a constructor argument ({@code RING_WAIT_STRATEGY}); the
 * no-argument constructor keeps {@link BlockingWaitStrategy}. Consumer threads are named
 * {@value #THREAD_NAME_PREFIX}1, 2 and so on, in the order the consumers were registered.
 *
 * P22-5: every slot holds the configured depth per side ({@code BOOK_DEPTH_LEVELS}); the
 * constructors without it use {@link BookSnapshotEvent#DEFAULT_DEPTH_LEVELS}.
 */
public final class SnapshotPipeline {

    private static final int RING_SIZE = 1024;

    private final Disruptor<BookSnapshotEvent> disruptor;
    private final RingBuffer<BookSnapshotEvent> ringBuffer;

    /** Consumer threads are named this plus 1, 2, ... in registration order. */
    public static final String THREAD_NAME_PREFIX = "snapshot-consumer-";

    public SnapshotPipeline() {
        this(new BlockingWaitStrategy());
    }

    /** With the wait strategy every consumer of this ring uses. */
    public SnapshotPipeline(WaitStrategy waitStrategy) {
        this(waitStrategy, BookSnapshotEvent.DEFAULT_DEPTH_LEVELS);
    }

    /** With the wait strategy and the depth per side every slot holds (validated by the carrier). */
    public SnapshotPipeline(WaitStrategy waitStrategy, int depthLevels) {
        disruptor = new Disruptor<>(
                new BookSnapshotEventFactory(depthLevels),
                RING_SIZE,
                namedDaemonThreads(),
                ProducerType.SINGLE,
                waitStrategy
        );
        disruptor.setDefaultExceptionHandler(new LogAndContinueExceptionHandler<>(
                "snapshot", s -> "BOOK lastSeq=" + s.lastSeq + " timestamp=" + s.timestamp));
        ringBuffer = disruptor.getRingBuffer();
    }

    /** Register one or more independent subscribers (each gets its own sequence). */
    @SafeVarargs
    public final void handleEventsWith(EventHandler<BookSnapshotEvent>... handlers) {
        disruptor.handleEventsWith(handlers);
    }

    /** Daemon threads, so a forgotten shutdown cannot wedge the JVM, each with a numbered name. */
    private static ThreadFactory namedDaemonThreads() {
        AtomicInteger count = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, THREAD_NAME_PREFIX + count.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    public void start() {
        disruptor.start();
    }

    public RingBuffer<BookSnapshotEvent> getRingBuffer() {
        return ringBuffer;
    }

    /**
     * True once every registered consumer has processed everything published. Graceful shutdown
     * drains by this, not by {@code Disruptor.shutdown()}, which skips a consumer whose thread
     * is not running (P15-3 finding).
     */
    public boolean isDrained() {
        return ringBuffer.getMinimumGatingSequence() >= ringBuffer.getCursor();
    }

    public void shutdown() {
        disruptor.shutdown();
    }

    /**
     * Stops the consumer threads without waiting for a backlog. For use after draining by
     * {@link #isDrained()}, so shutdown can never block on a consumer that cannot finish.
     */
    public void halt() {
        disruptor.halt();
    }
}