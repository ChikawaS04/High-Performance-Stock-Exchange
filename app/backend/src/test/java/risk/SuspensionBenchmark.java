package risk;

import config.ExchangeConfig;
import event.OrderEvent;
import integration.JournaledVenue;
import journal.JournaledPipeline;
import model.Side;
import model.TimeInForce;
import util.EpochNanoClock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;

import static risk.RiskOrders.*;

/**
 * Suspending a firm with many resting orders (P24-7a-2): how long until the stage has sent every CANCEL and until the
 * engine has applied the last, and what a house order waits meanwhile. The real journal, engine and stage, no
 * database. House IOC orders go in on a fixed schedule before, during and after; each is timed from its due time to
 * its outbound event.
 *
 * <pre>{@code java -cp ... risk.SuspensionBenchmark <scratch folder> [resting orders] [rounds] [gap in microseconds]}</pre>
 */
final class SuspensionBenchmark {

    private static final double[] T = {12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228, 2.201};
    private static final int BEFORE = 2_000;

    private SuspensionBenchmark() { }

    public static void main(String[] args) throws Exception {
        int resting = args.length > 1 ? Integer.parseInt(args[1]) : 10_000;
        int rounds = args.length > 2 ? Integer.parseInt(args[2]) : 8;
        long gap = (args.length > 3 ? Long.parseLong(args[3]) : 500L) * 1_000L;
        double[][] found = new double[8][rounds];
        for (int r = -2; r < rounds; r++) {   // two for warm-up
            double[] one = round(Files.createTempDirectory(Path.of(args[0]), "suspend"), resting, gap);
            if (r >= 0) for (int i = 0; i < one.length; i++) found[i][r] = one[i];
        }
        System.out.printf(Locale.ROOT, "%d resting orders, a house order every %d us, %d rounds, mean +/- 95%% interval%n",
                resting, gap / 1_000L, rounds);
        String[] names = {"answer (every CANCEL sent), ms", "last CANCEL applied, ms", "house p50 before, us",
                "house p50 during, us", "house p99 before, us", "house p99 during, us", "house max before, us",
                "house max during, us"};
        for (int i = 0; i < names.length; i++) {
            double[] x = found[i];
            double mean = Arrays.stream(x).average().orElseThrow();
            double var = Arrays.stream(x).map(v -> (v - mean) * (v - mean)).sum() / Math.max(1, rounds - 1);
            System.out.printf(Locale.ROOT, "  %-32s %9.1f +/- %.1f%n", names[i], mean,
                    T[Math.min(rounds - 2, T.length - 1)] * Math.sqrt(var / rounds));
        }
    }

    private static double[] round(Path root, int resting, long gap) throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("EXCHANGE_DATA_DIR", root.resolve("data").toString());
        env.put("AERON_DIR", root.resolve("aeron").toString());
        int most = 40_000;
        AtomicLongArray seen = new AtomicLongArray(most);
        AtomicLongArray cancelled = new AtomicLongArray(2);   // how many, and when the last was
        try (JournaledVenue venue = JournaledVenue.create(ExchangeConfig.from(env), JournaledPipeline.Seams.NONE)) {
            RiskStage stage = venue.riskStage(() -> PX);
            EpochNanoClock clock = new EpochNanoClock();
            stage.stampCancelsWith(clock);
            venue.outbound().handleEventsWith((e, sequence, end) -> {
                if (e.ownerParticipantId == HOUSE && e.orderId >= 0 && e.orderId < most) {
                    seen.compareAndSet((int) e.orderId, 0L, System.nanoTime());
                } else if (e.ownerParticipantId == FIRM && e.eventType == event.ExecutionEventType.ORDER_CANCELLED) {
                    cancelled.set(1, System.nanoTime());
                    cancelled.incrementAndGet(0);
                }
            });
            venue.startAndOpen(JournaledVenue.gateway(stage, clock));
            stage.offer(new RiskUpdate.Open(FIRM, true, wide(), 1_000_000_000L * PX, 0L));
            while (!stage.isDrained()) Thread.onSpinWait();
            for (int i = 1; i <= resting; i++) stage.publish(limit(i, Side.BUY, PX - 100L * (i % 200), 1L), null);
            while (!stage.isDrained() || venue.pipeline().appliedSeq() < resting + 1L) Thread.onSpinWait();
            TimeUnit.MILLISECONDS.sleep(200);   // the outbound side drains; not a wait anything depends on

            OrderEvent house = order(HOUSE, 1L, Side.SELL, 2L * PX, 1L, TimeInForce.IOC);
            CompletableFuture<Integer> answer = new CompletableFuture<>();
            long asked = 0L;
            long answered = 0L;
            long[] due = new long[most];
            int sent = 0;
            int after = 0;
            long next = System.nanoTime() + 1_000_000L;
            while (after < 200 && sent < most) {
                while (System.nanoTime() < next) Thread.onSpinWait();
                if (sent == BEFORE) {
                    asked = System.nanoTime();
                    if (!stage.ask(new StageRequest.Status(FIRM, 1L, true, answer))) throw new IllegalStateException("full");
                }
                house.orderId = sent;
                house.timestamp = clock.getAsLong();
                due[sent++] = next;
                stage.publish(house, null);
                next += gap;
                if (answered == 0L && answer.isDone()) answered = System.nanoTime();
                if (sent > BEFORE && cancelled.get(0) >= resting) after++;
            }
            int last = sent;
            while (seen.get(last - 1) == 0L) Thread.onSpinWait();
            if (answer.get(10, TimeUnit.SECONDS) != resting || cancelled.get(0) != resting) throw new IllegalStateException("cancelled " + cancelled.get(0));
            int end = BEFORE;
            while (end < last && due[end] < cancelled.get(1)) end++;
            double[] quiet = waits(seen, due, BEFORE / 2, BEFORE);
            double[] during = waits(seen, due, BEFORE, Math.max(end, BEFORE + 1));
            return new double[]{(answered - asked) / 1e6, (cancelled.get(1) - asked) / 1e6, quiet[0], during[0], quiet[1],
                    during[1], quiet[2], during[2]};
        }
    }

    private static double[] waits(AtomicLongArray seen, long[] due, int from, int to) {
        double[] us = new double[to - from];
        for (int i = from; i < to; i++) us[i - from] = (seen.get(i) - due[i]) / 1_000.0;
        Arrays.sort(us);
        return new double[]{us[us.length / 2], us[(int) (us.length * 0.99)], us[us.length - 1]};
    }
}
