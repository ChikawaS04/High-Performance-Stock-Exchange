package benchmark;

import com.lmax.disruptor.EventHandler;
import event.BookSnapshotEvent;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import publisher.WebSocketPublisher;
import util.BookFrameCache;

import java.util.concurrent.TimeUnit;

/**
 * P22-5 (D6): the cost of turning one BOOK snapshot into its JSON frame, at 20, 50 and 500 levels a
 * side of a synthetic full book (both sides at {@code levels}). It drives the publisher's real
 * snapshot handler with no client attached and a {@link BookFrameCache} wired, as in production, so
 * each call is exactly the per-frame work on the publisher thread: the Jackson node tree, the
 * {@code String}, and the cache write. Broadcasting to clients is not included.
 *
 * <p>Prices sit around $1,000.00 ({@code 10_000_000} units) one tick apart and sizes run from 100 to
 * a few thousand, so the digits per level match the live book. The encode allocates in proportion to
 * depth by design (a fresh tree and string per frame, P4); run with {@code -prof gc} for B/op.
 *
 * <p>Run on JDK 21: {@code mvn jmh:benchmark -Djmh.benchmarks=BookFrameEncodeBenchmark}, then with
 * {@code -Djmh.prof=gc}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(value = 3, jvmArgsAppend = {BenchSupport.ADD_EXPORTS, BenchSupport.MISC})
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class BookFrameEncodeBenchmark {

    private static final long BID_TOP = 10_000_000L;
    private static final long ASK_BOTTOM = 10_000_100L;
    private static final long TICK = 100L;

    /** Levels per side, both sides full: the old cap, P22-6's ladder target, and the new default cap. */
    @Param({"20", "50", "500"})
    public int levels;

    private BookSnapshotEvent snapshot;
    private EventHandler<BookSnapshotEvent> handler;
    private BookFrameCache cache;
    private long sequence;

    @Setup
    public void setUp() {
        snapshot = new BookSnapshotEvent(Math.max(levels, BookSnapshotEvent.MIN_DEPTH_LEVELS));
        for (int i = 0; i < levels; i++) {
            snapshot.bidPrices[i] = BID_TOP - i * TICK;
            snapshot.askPrices[i] = ASK_BOTTOM + i * TICK;
            snapshot.bidQtys[i] = 100L + 37L * i;
            snapshot.askQtys[i] = 100L + 41L * i;
        }
        snapshot.bidLevelCount = levels;
        snapshot.askLevelCount = levels;
        snapshot.bestBid = BID_TOP;
        snapshot.bestAsk = ASK_BOTTOM;
        snapshot.lastSeq = 1_234_567L;
        snapshot.timestamp = 1_765_000_000_000_000_000L;

        ChannelGroup noClients = new DefaultChannelGroup(ImmediateEventExecutor.INSTANCE);
        cache = new BookFrameCache();
        handler = new WebSocketPublisher(noClients, cache).snapshotHandler();
    }

    /** One BOOK frame encoded and cached; returns its length so JMH keeps the work. */
    @Benchmark
    public int encodeBookFrame() throws Exception {
        handler.onEvent(snapshot, ++sequence, true);
        return cache.get().length();
    }
}
