package risk;

import com.fasterxml.jackson.databind.ObjectMapper;
import event.OrderEvent;
import gateway.OrderGateway;
import integration.JournaledVenue;
import model.OrdType;
import model.Side;
import model.TimeInForce;
import net.JsonToFix;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import publisher.ExecutionFrames;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static risk.RiskOrders.*;

/** The risk stage in the journaled venue, from raw FIX bytes (P24-5). No database: the accounts are handed over. */
class RiskVenueTest {

    @TempDir
    Path root;

    private final List<String> refusals = Collections.synchronizedList(new ArrayList<>());

    /** What reached the engine, which is what the journal holds, and the frames made of what the engine published. */
    private static final class Seen {
        final List<String> commands = Collections.synchronizedList(new ArrayList<>());
        final List<String> frames = Collections.synchronizedList(new ArrayList<>());
        private final ExecutionFrames json = new ExecutionFrames(new ObjectMapper());

        void command(OrderEvent e) {
            commands.add(e.eventType + " " + e.orderId + " " + e.side + " " + e.ordType + " " + e.tif + " "
                    + e.price + " " + e.quantity + " " + e.maxFloor + " " + e.originalOrderId + " " + e.participantId
                    + " " + e.traderId + " " + e.timestamp + " " + e.businessDate);
        }

        JournaledVenue venue(Path root) {
            JournaledVenue venue = JournaledVenue.create(root, this::command);
            venue.outbound().handleEventsWith((e, sequence, end) -> frames.add(json.toJson(e)));
            return venue;
        }
    }

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for " + what);
            LockSupport.parkNanos(200_000L);
        }
    }

    private static byte[] fix(long id, Side side, OrdType type, long price, long quantity, TimeInForce tif, long peak) {
        return JsonToFix.newOrderSingle(id, side, type, price, quantity, "ASML", tif, peak);
    }

    private static byte[] fix(long id, Side side, long price, long quantity) {
        return fix(id, side, OrdType.LIMIT, price, quantity, TimeInForce.GTC, 0L);
    }

    private void external(OrderGateway gateway, byte[] frame) {
        gateway.onFrame(frame, FIRM, TRADER, (id, participant, reason) -> refusals.add(id + " " + reason));
    }

    /** Every command the stage passed has been applied, and every event of it read by the stage. */
    private static void settle(JournaledVenue venue, RiskStage stage, long commands) {
        await("the stage", stage::isDrained);
        await("command " + commands, () -> venue.pipeline().appliedSeq() == commands);
        await("the events", () -> venue.outbound().getRingBuffer().getMinimumGatingSequence()
                == venue.outbound().getRingBuffer().getCursor());
    }

    @Test
    void aRefusedOrderIsNeitherJournaledNorReplayed() throws IOException {
        Seen first = new Seen();
        try (JournaledVenue venue = first.venue(root)) {
            RiskStage stage = venue.riskStage(() -> PX);
            AtomicLong clock = new AtomicLong(1_000L);
            OrderGateway gateway = JournaledVenue.gateway(stage, clock::incrementAndGet);
            venue.startAndOpen(gateway);
            assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, limits(100L, 1_000_000_000L, 1_000, 10, -1L),
                    10L * PX, 5L)));
            external(gateway, fix(1L, Side.BUY, PX, 10L));
            external(gateway, fix(2L, Side.BUY, PX, 1L));                                       // no cash left
            external(gateway, fix(3L, Side.SELL, PX, 6L));                                      // holds 5
            external(gateway, fix(4L, Side.BUY, 2L * PX, 1L));                                  // collar
            external(gateway, fix(5L, Side.BUY, PX, 101L));                                     // size
            external(gateway, fix(6L, Side.SELL, OrdType.PEG_MID, -1L, 5L, TimeInForce.IOC, 0L));
            gateway.onFrame(fix(7L, Side.SELL, PX, 4L));                                        // the house fills 4
            external(gateway, JsonToFix.orderCancelRequest(8L, 1L));
            settle(venue, stage, 5L);
            assertEquals(List.of("2 BUYING_POWER", "3 INSUFFICIENT_POSITION", "4 PRICE_COLLAR", "5 ORDER_SIZE"), refusals);
            assertEquals(6L, stage.checked());
        }
        assertEquals(5, first.commands.size(), "the open and 1, 6, 7 and 8");
        assertEquals(List.of("-1", "1", "6", "7", "8"), first.commands.stream().map(c -> c.split(" ")[1]).toList());
        for (int id = 2; id <= 5; id++) {
            String field = "\"orderId\":" + id + ",";
            assertTrue(first.frames.stream().noneMatch(f -> f.contains(field)), "no event names order " + id);
        }

        // Without the shutdown's snapshot the whole journal is replayed.
        try (Stream<Path> files = Files.list(JournaledVenue.config(root).snapshotDir())) {
            for (Path file : files.toList()) Files.delete(file);
        }
        Seen second = new Seen();
        try (JournaledVenue venue = second.venue(root)) {
            OrderGateway gateway = JournaledVenue.gateway(venue.riskStage(() -> PX), () -> 1L);
            venue.startAndOpen(gateway);
        }
        assertEquals(first.commands, second.commands, "replay applies the same commands and nothing else");
    }

    /**
     * P24-6: after a restart the stage holds the order recovery left resting, refuses the account's NEWs until its
     * wallet is loaded, and then checks them against both. The house trades on throughout.
     */
    @Test
    void aRestartedVenueHoldsTheRecoveredOrderAndChecksOnceTheAccountIsLoaded() {
        try (JournaledVenue venue = JournaledVenue.create(root)) {
            RiskStage stage = venue.riskStage(() -> PX);
            OrderGateway gateway = JournaledVenue.gateway(stage, () -> 1L);
            venue.startAndOpen(gateway);
            assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, wide(), 100L * PX, 0L)));
            external(gateway, fix(1L, Side.BUY, PX, 10L));
            settle(venue, stage, 2L);
        }
        Seen seen = new Seen();
        try (JournaledVenue venue = seen.venue(root)) {
            RiskStage stage = venue.riskStage(() -> PX);
            OrderGateway gateway = JournaledVenue.gateway(stage, () -> 1L);
            venue.startAndOpen(gateway);
            assertEquals("OFF", venue.pipeline().risk().state());
            assertNull(venue.pipeline().risk().reason());
            external(gateway, fix(2L, Side.BUY, PX, 1L));                      // pending: not loaded yet
            settle(venue, stage, 2L);
            assertEquals(List.of("2 RISK_UNAVAILABLE"), refusals);
            assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, wide(), 100L * PX, 0L)));   // as the rebuild would
            external(gateway, fix(3L, Side.BUY, PX, 10L));                     // 90 free beside the recovered 10
            external(gateway, fix(4L, Side.BUY, PX, 81L));                     // 80 free now
            gateway.onFrame(fix(5L, Side.SELL, PX, 4L));                       // the house sells into the recovered bid
            external(gateway, JsonToFix.orderCancelRequest(6L, 1L));           // and its owner takes the rest out
            settle(venue, stage, 5L);
            external(gateway, fix(7L, Side.BUY, PX + 100L, 87L, TimeInForce.IOC));   // cash 96, held 10: 86 at PX
            external(gateway, fix(8L, Side.BUY, PX, 86L, TimeInForce.IOC));
            settle(venue, stage, 6L);
            assertEquals(List.of("2 RISK_UNAVAILABLE", "4 BUYING_POWER", "7 BUYING_POWER"), refusals);
            assertFalse(venue.engine().hasOpenOrder(FIRM, 1L));
            assertTrue(venue.engine().hasOpenOrder(FIRM, 3L));
            assertTrue(seen.frames.stream().anyMatch(f -> f.contains("ORDER_FILLED") && f.contains("\"orderId\":5,")));
        }
    }

    private static byte[] fix(long id, Side side, long price, long quantity, TimeInForce tif) {
        return fix(id, side, OrdType.LIMIT, price, quantity, tif, 0L);
    }

    /** Participant 1 with the stage in front and without it: the same journal and the same frames, field for field. */
    @Test
    void theHousesJournalAndFramesAreUnchanged() {
        Seen direct = new Seen();
        try (JournaledVenue venue = direct.venue(root.resolve("direct"))) {
            AtomicLong clock = new AtomicLong(1_000L);
            script(venue, venue.gateway(clock::incrementAndGet));
        }
        Seen staged = new Seen();
        try (JournaledVenue venue = staged.venue(root.resolve("staged"))) {
            AtomicLong clock = new AtomicLong(1_000L);
            RiskStage stage = venue.riskStage(() -> -1L);   // nothing the checks would need exists
            script(venue, JournaledVenue.gateway(stage, clock::incrementAndGet));
            assertEquals(0L, stage.checked());
        }
        assertTrue(direct.frames.size() > 2_000, direct.frames.size() + " frames");
        assertEquals(direct.commands, staged.commands);
        assertEquals(direct.frames, staged.frames);
    }

    /** Every order type and TIF, rejects, cancels that miss and a date roll, as the house. */
    private static void script(JournaledVenue venue, OrderGateway gateway) {
        venue.startAndOpen(gateway);
        Random random = new Random(3L);
        for (int i = 0; i < 3_000; i++) {
            long id = 1L + random.nextInt(200);
            Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
            long quantity = 1L + random.nextInt(500_000);
            TimeInForce tif = TimeInForce.values()[random.nextInt(3)];
            long price = PX + 100L * (random.nextInt(21) - 10);
            gateway.onFrame(switch (random.nextInt(6)) {
                case 0 -> JsonToFix.orderCancelRequest(10_000L + i, id);
                case 1 -> fix(id, side, OrdType.PEG_MID, -1L, quantity, tif, 0L);
                case 2 -> fix(id, side, OrdType.LIMIT, price, quantity, TimeInForce.GTC, 1L + random.nextInt((int) quantity));
                default -> fix(id, side, OrdType.LIMIT, price, quantity, tif, 0L);
            });
            if (i == 1_500) {
                venue.sessionController(gateway).close(JournaledVenue.BUSINESS_DATE);
                venue.sessionController(gateway).open(JournaledVenue.BUSINESS_DATE + 1);
            }
        }
    }

    /** Amendment g, through the venue: no trade, no candle and no market open, then each in turn. */
    @Test
    void withoutAReferenceNothingExternalTradesUntilOneExists() {
        try (JournaledVenue venue = JournaledVenue.create(root)) {
            AtomicLong marketOpen = new AtomicLong(-1L);
            RiskStage stage = venue.riskStage(marketOpen::get);
            OrderGateway gateway = JournaledVenue.gateway(stage, () -> 1L);
            venue.startAndOpen(gateway);
            assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, limits(100L, 1_000_000_000L, 1_000, 10, -1L),
                    1_000L * PX, 50L)));
            external(gateway, fix(1L, Side.BUY, PX, 1L));
            external(gateway, fix(2L, Side.BUY, OrdType.PEG_MID, -1L, 1L, TimeInForce.GTC, 0L));
            external(gateway, fix(3L, Side.SELL, OrdType.PEG_MID, -1L, 1L, TimeInForce.IOC, 0L));
            await("three refusals", () -> refusals.size() == 3);
            marketOpen.set(2L * PX);
            external(gateway, fix(4L, Side.BUY, PX, 1L));
            external(gateway, fix(5L, Side.BUY, 2L * PX, 1L));
            external(gateway, fix(6L, Side.BUY, OrdType.PEG_MID, -1L, 1L, TimeInForce.GTC, 0L));
            settle(venue, stage, 3L);
            assertTrue(stage.offer(new RiskUpdate.LastClose(3L * PX)));
            external(gateway, fix(7L, Side.BUY, 2L * PX, 1L));
            external(gateway, fix(8L, Side.BUY, 3L * PX, 1L));
            settle(venue, stage, 4L);
            gateway.onFrame(fix(9L, Side.BUY, 4L * PX, 1L));                   // the house trades with itself at 4 x PX
            gateway.onFrame(fix(10L, Side.SELL, 4L * PX, 1L));
            settle(venue, stage, 6L);
            external(gateway, fix(11L, Side.BUY, 3L * PX, 1L));
            external(gateway, fix(12L, Side.SELL, 4L * PX, 1L));
            settle(venue, stage, 7L);
            assertEquals(List.of("1 NO_REFERENCE_PRICE", "2 NO_REFERENCE_PRICE", "3 NO_REFERENCE_PRICE",
                    "4 PRICE_COLLAR", "7 PRICE_COLLAR", "11 PRICE_COLLAR"), refusals);
        }
    }

    /**
     * Two firms and the house as fast as the gateway can send them, so orders are checked while earlier ones are still
     * on their way to the engine. What the stage ends with is what the engine holds, and no account ever overspent.
     */
    @Test
    void atFullSpeedTheStageEndsWithTheEnginesOpenOrders() {
        long[] firms = {FIRM, FIRM + 1L};
        RiskStage stage;
        JournaledVenue venue = JournaledVenue.create(root);
        long[][] resting = new long[2][3];
        List<String> broke = Collections.synchronizedList(new ArrayList<>());
        long[] cash = {60L * PX, 60L * PX};
        long[] held = {60L, 60L};
        venue.outbound().handleEventsWith((e, sequence, end) -> {
            if (e.filledQuantity <= 0L) return;
            for (int f = 0; f < 2; f++) {
                boolean aggressorBuys = e.aggressorSide == Side.BUY;
                if (e.aggressorParticipantId == firms[f]) move(f, aggressorBuys, e.price * e.filledQuantity, e.filledQuantity, cash, held);
                if (e.passiveParticipantId == firms[f]) move(f, !aggressorBuys, e.price * e.filledQuantity, e.filledQuantity, cash, held);
                if (cash[f] < 0L || held[f] < 0L) broke.add(firms[f] + " at " + e.seq + ": " + cash[f] + " " + held[f]);
            }
        });
        try (venue) {
            stage = venue.riskStage(() -> PX);
            OrderGateway gateway = JournaledVenue.gateway(stage, () -> 1L);
            venue.startAndOpen(gateway);
            for (long firm : firms) assertTrue(stage.offer(new RiskUpdate.Open(firm, true, wide(), 60L * PX, 60L)));
            Random random = new Random(9L);
            long sent = 0L;
            for (int i = 0; i < 30_000; i++) {
                int who = random.nextInt(3);
                long id = 1L + random.nextInt(100);
                Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
                byte[] frame = random.nextInt(5) == 0 ? JsonToFix.orderCancelRequest(10_000L + i, id)
                        : fix(id, side, OrdType.LIMIT, PX + 100L * (random.nextInt(11) - 5), 1L + random.nextInt(20),
                                TimeInForce.values()[random.nextInt(3)], 0L);
                if (who == 2) gateway.onFrame(frame);
                else gateway.onFrame(frame, firms[who], TRADER, (a, b, c) -> refusals.add("x"));
                sent++;
            }
            await("the stage", stage::isDrained);
            settle(venue, stage, 1L + sent - refusals.size());
            venue.engine().visitResting((o, pegged) -> {
                for (int f = 0; f < 2; f++) {
                    if (o.getParticipantID() != firms[f]) continue;
                    resting[f][o.getSide() == Side.BUY ? 0 : 1] += o.getQuantity();
                    resting[f][2]++;
                }
            });
        }
        assertTrue(refusals.size() > 1_000, "refused " + refusals.size());
        assertEquals(refusals.size(), stage.refused(RiskReason.BUYING_POWER) + stage.refused(RiskReason.INSUFFICIENT_POSITION));
        assertTrue(broke.isEmpty(), broke::toString);
        assertTrue(stage.book().nothingInFlight());
        for (int f = 0; f < 2; f++) {
            Exposure x = stage.book().exposure(firms[f]);
            assertEquals(List.of(cash[f], held[f]), List.of(x.cash, x.position), "the wallet is the fills");
            assertEquals(List.of(resting[f][0], resting[f][1], resting[f][2]),
                    List.of(x.openBuyQuantity, x.openSellQuantity, (long) x.openOrders));
        }
    }

    private static void move(int f, boolean buys, long value, long quantity, long[] cash, long[] held) {
        cash[f] += buys ? -value : value;
        held[f] += buys ? quantity : -quantity;
    }

    /** The types of NEW the parser lets through, all from an external participant and all from raw FIX. */
    @Test
    void everyOrderTypeAndTimeInForceIsCheckedAndReserved() {
        JournaledVenue venue = JournaledVenue.create(root);
        RiskStage stage;
        try (venue) {
            stage = venue.riskStage(() -> PX);
            OrderGateway gateway = JournaledVenue.gateway(stage, () -> 1L);
            venue.startAndOpen(gateway);
            assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, limits(100L, 1_000_000_000L, 1_000, 10, -1L),
                    1_000L * PX, 0L)));
            long id = 0L;
            for (TimeInForce tif : TimeInForce.values()) {
                external(gateway, fix(++id, Side.BUY, OrdType.LIMIT, PX, 1L, tif, 0L));
                external(gateway, fix(++id, Side.BUY, OrdType.LIMIT, PX, 10L, tif, 2L));
                external(gateway, fix(++id, Side.BUY, OrdType.PEG_MID, -1L, 1L, tif, 0L));
            }
            settle(venue, stage, 10L);
        }
        assertEquals(List.of(), refusals);
        assertEquals(9L, stage.checked());
        Exposure x = stage.book().exposure(FIRM);
        assertEquals(3, x.openOrders, "the GTC limit, iceberg and peg");
        assertEquals(12L, x.openBuyQuantity);
        assertEquals(PX + 10L * PX + PX * 11L / 10L, x.reservedCash);
    }
}
