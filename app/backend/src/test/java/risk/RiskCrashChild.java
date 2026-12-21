package risk;

import gateway.OrderGateway;
import integration.JournaledVenue;
import model.OrdType;
import model.Prices;
import model.Side;
import model.TimeInForce;
import net.JsonToFix;

import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * The process {@link RiskHardKillTest} kills (P24-6): the venue with the risk stage on the directory given first,
 * two firms' wallets handed to the stage, then a seeded stream of the firms' orders and the house's, as fast as the
 * gateway takes them. It prints {@code SENT n} after every {@value #EVERY} frames and never shuts down, so it dies
 * with commands in every stage of the pipeline: in the command ring, journaled but not applied, applied with events
 * not yet recorded.
 */
public final class RiskCrashChild {

    static final long A = 1_001L;
    static final long B = 1_002L;
    static final long TRADER = 7L;
    static final long PX = 1_000_000L;
    static final long CASH = 1_000_000L * PX;
    static final long SHARES = 1_000_000L;
    static final int FRAMES = 6_000;
    static final int EVERY = 100;

    private RiskCrashChild() { }

    public static void main(String[] args) {
        Path root = Path.of(args[0]);
        Random random = new Random(Long.parseLong(args[1]));
        JournaledVenue venue = JournaledVenue.create(root);
        RiskStage stage = venue.riskStage(() -> PX);
        AtomicLong clock = new AtomicLong(1_000L);
        OrderGateway gateway = JournaledVenue.gateway(stage, clock::incrementAndGet);
        venue.startAndOpen(gateway);
        for (long firm : new long[]{A, B}) {
            while (!stage.offer(new RiskUpdate.Open(firm, true, RiskOrders.wide(), CASH, SHARES))) Thread.onSpinWait();
        }
        long[] next = {1L, 1L};
        long houseId = 1_000_000L;
        for (int i = 1; i <= FRAMES; i++) {
            long price = PX + (random.nextInt(11) - 5) * Prices.TICK;
            long quantity = 1L + random.nextInt(40);
            Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
            int firmIndex = random.nextInt(2);
            int kind = random.nextInt(10);
            if (kind >= 7) {
                gateway.onFrame(JsonToFix.newOrderSingle(houseId++, side, OrdType.LIMIT, price, quantity, "ASML",
                        TimeInForce.GTC, 0L));
            } else {
                long id = next[firmIndex]++;
                byte[] frame = switch (kind) {
                    case 0, 1, 2 -> JsonToFix.newOrderSingle(id, side, OrdType.LIMIT, price, quantity, "ASML",
                            TimeInForce.GTC, 0L);
                    case 3 -> JsonToFix.newOrderSingle(id, side, OrdType.LIMIT, price, quantity, "ASML",
                            TimeInForce.IOC, 0L);
                    case 4 -> JsonToFix.newOrderSingle(id, side, OrdType.LIMIT, price, quantity, "ASML",
                            TimeInForce.FOK, 0L);
                    case 5 -> JsonToFix.newOrderSingle(id, side, OrdType.LIMIT, price, 20L + quantity, "ASML",
                            TimeInForce.GTC, 5L);
                    default -> JsonToFix.orderCancelRequest(id, 1L + random.nextInt((int) id));
                };
                gateway.onFrame(frame, firmIndex == 0 ? A : B, TRADER, (o, p, r) -> { });
            }
            if (i % EVERY == 0) {
                System.out.println("SENT " + i);
                System.out.flush();
            }
        }
        while (true) {
            LockSupport.parkNanos(1_000_000_000L);
        }
    }
}
