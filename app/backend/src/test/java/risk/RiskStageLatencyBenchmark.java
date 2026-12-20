package risk;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.RingBuffer;
import event.ExecutionEventFactory;
import event.OrderEvent;
import event.OrderEventFactory;
import gateway.CommandSink;
import model.Side;
import model.TimeInForce;

import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

import static risk.RiskOrders.*;

/**
 * What the risk stage adds to a house NEW (P24-5, amendment b): from the gateway's publish to the order being visible
 * on the inbound ring, with each way of waiting and, as the zero line, published straight onto that ring.
 *
 * <p>A timed harness and not JMH, because the order ends on another thread and the case that matters is one order
 * after a pause, which a JMH loop does not have. The reader of the inbound ring spins, so nothing but the stage waits.
 *
 * <ul>
 *   <li>idle: one order every 2 to 10 ms, at random, so the stage has stopped spinning and is parked;</li>
 *   <li>load: one order every 10 microseconds (100,000 a second) on a fixed schedule, so a late one does not hold
 *       back the next.</li>
 * </ul>
 *
 * The ways run in turn within a round and the rounds repeat, so a slow spell of the machine falls on all of them. The
 * interval printed is the 95% t interval of the per-round percentiles over the rounds.
 *
 * <pre>{@code java -cp ... risk.RiskStageLatencyBenchmark [rounds] [idle orders] [load orders]}</pre>
 */
final class RiskStageLatencyBenchmark {

    private static final String[] WAYS = {"direct", "UNPARK", "BACKOFF", "SPIN"};
    /** Two-sided 95% quantiles of Student's t for 1 to 14 degrees of freedom. */
    private static final double[] T = {12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228, 2.201,
            2.179, 2.160, 2.145};

    private RiskStageLatencyBenchmark() { }

    public static void main(String[] args) {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 10;
        int idle = args.length > 1 ? Integer.parseInt(args[1]) : 1_000;
        int load = args.length > 2 ? Integer.parseInt(args[2]) : 200_000;
        for (String way : WAYS) run(way, 200_000, 10_000L, 10_000L);   // warm-up
        // [case][way][percentile][round]
        double[][][][] found = new double[2][WAYS.length][4][rounds];
        for (int r = 0; r < rounds; r++) {
            for (int w = 0; w < WAYS.length; w++) {
                int at = (w + r) % WAYS.length;
                store(found[0][at], r, run(WAYS[at], idle, 2_000_000L, 10_000_000L));
                store(found[1][at], r, run(WAYS[at], load, 10_000L, 10_000L));
            }
        }
        System.out.printf(Locale.ROOT, "%s %s, Java %s, %d processors, %d rounds%n", System.getProperty("os.name"),
                System.getProperty("os.version"), System.getProperty("java.version"),
                Runtime.getRuntime().availableProcessors(), rounds);
        print("idle, " + idle + " orders a round", found[0], rounds);
        print("load, " + load + " orders a round", found[1], rounds);
    }

    private static void store(double[][] into, int round, long[] nanos) {
        Arrays.sort(nanos);
        into[0][round] = nanos[nanos.length / 2] / 1_000.0;
        into[1][round] = nanos[(int) (nanos.length * 0.99)] / 1_000.0;
        into[2][round] = nanos[(int) (nanos.length * 0.999)] / 1_000.0;
        into[3][round] = nanos[nanos.length - 1] / 1_000.0;
    }

    private static void print(String title, double[][][] found, int rounds) {
        System.out.println(title + " (microseconds: mean over rounds +/- 95% interval; max is the largest of all)");
        for (int w = 0; w < WAYS.length; w++) {
            System.out.printf(Locale.ROOT, "  %-8s p50 %s   p99 %s   p99.9 %s   max %9.1f%n", WAYS[w],
                    interval(found[w][0], rounds), interval(found[w][1], rounds), interval(found[w][2], rounds),
                    Arrays.stream(found[w][3]).max().orElseThrow());
        }
    }

    private static String interval(double[] x, int n) {
        double mean = Arrays.stream(x).average().orElseThrow();
        double var = Arrays.stream(x).map(v -> (v - mean) * (v - mean)).sum() / Math.max(1, n - 1);
        double half = n < 2 ? Double.NaN : T[Math.min(n - 2, T.length - 1)] * Math.sqrt(var / n);
        return String.format(Locale.ROOT, "%8.2f +/- %-7.2f", mean, half);
    }

    /** One run of {@code orders}; the gap between two is uniform between the bounds. */
    private static long[] run(String way, int orders, long minGap, long maxGap) {
        RingBuffer<OrderEvent> inbound =
                RingBuffer.createSingleProducer(new OrderEventFactory(), 1_024, new BusySpinWaitStrategy());
        EventPoller<OrderEvent> reader = inbound.newPoller();
        inbound.addGatingSequences(reader.getSequence());
        RiskStage stage = null;
        CommandSink sink = CommandSink.ring(inbound);
        if (!way.equals("direct")) {
            stage = new RiskStage(inbound, RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1_024), 0L,
                    () -> PX, (c, t) -> t.printStackTrace(), RiskStage.Waiting.valueOf(way));
            stage.start();
            sink = stage;
        }
        long[] sent = new long[orders];
        long[] took = new long[orders];
        Thread sequencer = new Thread(() -> {
            EventPoller.Handler<OrderEvent> stamp = (e, sequence, end) -> {
                took[(int) sequence] = System.nanoTime();
                return true;
            };
            try {
                while (reader.getSequence().get() < orders - 1L) {
                    if (reader.poll(stamp) != EventPoller.PollState.PROCESSING) Thread.onSpinWait();
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "reader");
        sequencer.start();
        OrderEvent order = order(HOUSE, 1L, Side.BUY, PX, 1L, TimeInForce.GTC);
        Random random = new Random(1L);
        long due = System.nanoTime() + 5_000_000L;
        for (int i = 0; i < orders; i++) {
            while (System.nanoTime() < due) Thread.onSpinWait();
            sent[i] = System.nanoTime();
            sink.publish(order, null);
            due += minGap == maxGap ? minGap : minGap + (long) (random.nextDouble() * (maxGap - minGap));
        }
        try {
            sequencer.join();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        if (stage != null) stage.stop(10_000L);
        for (int i = 0; i < orders; i++) took[i] -= sent[i];
        return took;
    }
}
