package benchmark;

import event.L3Event;
import event.L3EventType;
import market.L3Book;
import model.Side;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import publisher.L3Frames;

import java.util.concurrent.TimeUnit;

/**
 * P23-2 (item j): the cost of encoding one L3 frame on the builder thread. {@link #encodeEvent} is one
 * EXECUTE event frame, the work done once per event whatever the subscriber count (the per-subscriber
 * write is a retained duplicate of these bytes, not measured here). {@link #encodeSnapshot} is a join
 * snapshot at the bots' book (P23-0 F4: 45 levels a side, 1 order a level, the touch 4 orders a side,
 * about 96 orders).
 *
 * <p>Run on JDK 21: {@code mvn jmh:benchmark -Djmh.benchmarks=L3FrameEncodeBenchmark}, then with
 * {@code -Djmh.prof=gc} for B/op.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(value = 3, jvmArgsAppend = {BenchSupport.ADD_EXPORTS, BenchSupport.MISC})
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class L3FrameEncodeBenchmark {

    private static final long BID_TOP = 10_000_000L;
    private static final long ASK_BOTTOM = 10_000_100L;
    private static final long TICK = 100L;
    private static final int LEVELS = 45;
    private static final int TOUCH_ORDERS = 4;

    private final L3Frames frames = new L3Frames();
    private final L3Book book = new L3Book();
    private final L3Event event = new L3Event();
    private long seq = 1_000_000L;

    @Setup
    public void setUp() {
        long ref = 16_600_000L;
        for (int i = 0; i < LEVELS; i++) {
            int orders = i == 0 ? TOUCH_ORDERS : 1;
            for (int o = 0; o < orders; o++) {
                book.add(ref++, Side.BUY, BID_TOP - i * TICK, 100L + 100L * (i % 3));
                book.add(ref++, Side.SELL, ASK_BOTTOM + i * TICK, 100L + 100L * (i % 3));
            }
        }
        event.type = L3EventType.EXECUTE;
        event.ref = 16_620_001L;
        event.side = Side.SELL;
        event.price = ASK_BOTTOM;
        event.qty = 200L;
        event.tradeId = 694_301L;
        event.execSeq = 16_620_412L;
        event.businessDate = 20261211;
        event.timestamp = 1_765_459_200_123_456_789L;
        event.commandSeq = 16_620_400L;
    }

    /** One L3 event frame; returns its length so JMH keeps the work. */
    @Benchmark
    public int encodeEvent() {
        return frames.event(event, ++seq).length;
    }

    /** One join snapshot of the bots' book; returns its length. */
    @Benchmark
    public int encodeSnapshot() {
        return frames.snapshot(book, seq, 16_620_412L, 20261211, 1_765_459_200_123_456_789L).length;
    }
}
