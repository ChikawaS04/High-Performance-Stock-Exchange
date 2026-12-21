package risk;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.RingBuffer;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.ExecutionEventType;
import event.OrderEvent;
import event.OrderEventFactory;
import event.OrderEventType;
import gateway.NewOrderAdmission;
import gateway.OrderGateway;
import model.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static risk.RiskOrders.*;

/** The stage's thread between two rings (P24-5, D12). The test is the gateway; where needed, also the engine. */
class RiskStageTest {

    private final List<Throwable> fatals = Collections.synchronizedList(new ArrayList<>());
    private final List<String> refusals = Collections.synchronizedList(new ArrayList<>());
    private RingBuffer<OrderEvent> inbound;
    private RingBuffer<ExecutionEvent> outbound;
    private EventPoller<OrderEvent> engineSide;
    private RiskStage stage;

    private void start(int ring, long journaled, LongSupplier marketOpen, RiskStage.Waiting waiting) {
        inbound = RingBuffer.createSingleProducer(new OrderEventFactory(), ring, new BusySpinWaitStrategy());
        outbound = RingBuffer.createSingleProducer(new ExecutionEventFactory(), ring, new BusySpinWaitStrategy());
        engineSide = inbound.newPoller();
        inbound.addGatingSequences(engineSide.getSequence());
        stage = new RiskStage(inbound, outbound, journaled, marketOpen, (c, t) -> fatals.add(t), waiting);
        stage.start();
    }

    private void start(long journaled) {
        start(1_024, journaled, () -> PX, RiskStage.Waiting.UNPARK);
    }

    @AfterEach
    void stop() {
        if (stage != null) assertTrue(stage.stop(10_000L));
    }

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for " + what);
            LockSupport.parkNanos(100_000L);
        }
    }

    private void publish(OrderEvent e) {
        stage.publish(e, (id, participant, reason) -> refusals.add(id + " " + participant + " " + reason));
    }

    private void settle() {
        await("the stage", stage::isDrained);
    }

    private List<Long> forwarded() {
        List<Long> ids = new ArrayList<>();
        for (long s = 0; s <= inbound.getCursor(); s++) ids.add(inbound.get(s).orderId);
        return ids;
    }

    /** Kickoff: two NEWs in quick succession that together exceed buying power. Nothing has answered either. */
    @Test
    void exactlyOneOfTwoQuickOrdersPasses() {
        start(0L);
        assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, wide(), 15L * PX, 0L)));
        publish(limit(1L, Side.BUY, PX, 10L));
        publish(limit(2L, Side.BUY, PX, 10L));
        settle();
        assertEquals(List.of(1L), forwarded());
        assertEquals(List.of("2 1001 BUYING_POWER"), refusals);
        assertEquals(2L, stage.checked());
        assertEquals(1L, stage.refused(RiskReason.BUYING_POWER));
    }

    @Test
    void theHouseCancelsAndSessionCommandsPassUncheckedAndUnchanged() {
        start(0L);
        OrderEvent house = order(HOUSE, 1L, Side.BUY, 777_700L, 9L, model.TimeInForce.IOC);
        house.maxFloor = 3L;
        house.timestamp = 55L;
        publish(house);
        publish(cancel(FIRM, 2L, 1L));   // an account nobody has loaded
        publish(session(OrderEventType.SESSION_OPEN, 20261102));
        publish(order(OrderEvent.NO_PARTICIPANT, 4L, Side.BUY, PX, 1L, model.TimeInForce.GTC));
        publish(limit(5L, Side.BUY, PX, 1L));
        settle();
        assertEquals(List.of(1L, 2L, -1L, 4L), forwarded(), "no participant is the engine's own reject");
        assertEquals(List.of("5 1001 RISK_UNAVAILABLE"), refusals);
        OrderEvent copy = inbound.get(0L);
        assertEquals(List.of(777_700L, 9L, 3L, 55L, 1L), List.of(copy.price, copy.quantity, copy.maxFloor, copy.timestamp,
                copy.participantId));
        assertEquals("OFF", stage.state());
        assertNull(stage.reason());
    }

    /** P24-6 lifts P24-5's amendment e: a journal with history refuses nothing once the account is loaded. */
    @Test
    void aJournalWithHistoryChecksExternalOrdersOnceTheirAccountIsLoaded() {
        start(5L);
        publish(limit(1L, Side.BUY, PX, 1L));
        settle();
        assertEquals(List.of("1 1001 RISK_UNAVAILABLE"), refusals, "not loaded yet");
        assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, wide(), 1_000L * PX, 1_000L)));
        publish(limit(2L, Side.BUY, PX, 1L));
        publish(order(HOUSE, 3L, Side.BUY, PX, 1L, model.TimeInForce.GTC));
        publish(cancel(FIRM, 4L, 2L));
        settle();
        assertEquals(List.of(2L, 3L, 4L), forwarded());
        assertEquals(1, refusals.size());
        assertEquals("OFF", stage.state());
        assertNull(stage.reason());
    }

    /**
     * Finding A. Both rings hold 8 and every command makes 4 events, so the engine is always waiting for room in the
     * outbound ring while the stage waits for room in the inbound one. A stage that blocked on either would hang.
     */
    @ParameterizedTest
    @EnumSource(RiskStage.Waiting.class)
    void fullRingsOnBothSidesDoNotDeadlockAndKeepTheOrder(RiskStage.Waiting waiting) throws Exception {
        start(8, 0L, () -> PX, waiting);
        int commands = 2_000;   // a full ring costs the Disruptor about 1 ms a wait on Windows
        List<Long> seen = new ArrayList<>();
        AtomicBoolean stop = new AtomicBoolean();
        Thread engine = new Thread(() -> {
            try {
                while (!stop.get()) {
                    EventPoller.PollState state = engineSide.poll((e, sequence, end) -> {
                        seen.add(e.eventType == OrderEventType.NEW_ORDER ? e.orderId : -e.businessDate);
                        for (int i = 0; i < 4; i++) {
                            long s = outbound.next();   // blocks while the stage has not read
                            ExecutionEvent out = outbound.get(s);
                            out.eventType = ExecutionEventType.ORDER_ACCEPTED;
                            out.commandSeq = seen.size();
                            outbound.publish(s);
                        }
                        return true;
                    });
                    if (state != EventPoller.PollState.PROCESSING) Thread.onSpinWait();
                }
            } catch (Throwable t) {
                fatals.add(t);
            }
        }, "test-engine");
        engine.setDaemon(true);
        engine.start();
        for (int i = 1; i <= commands; i++) {
            publish(i % 100 == 0 ? session(OrderEventType.SESSION_CLOSE, i)
                    : order(HOUSE, i, Side.BUY, PX, 1L, model.TimeInForce.GTC));
        }
        await("every command", () -> engineSide.getSequence().get() == commands - 1L);
        await("every event", () -> outbound.getMinimumGatingSequence() == outbound.getCursor());
        stop.set(true);
        engine.join(10_000L);
        assertTrue(fatals.isEmpty(), () -> fatals.toString());
        assertEquals(commands, seen.size());
        for (int i = 1; i <= commands; i++) assertEquals(i % 100 == 0 ? -i : i, seen.get(i - 1));
        assertTrue(stage.queueDepthMax() >= 1 && stage.queueDepthMax() <= RiskStage.RING_SIZE);
        assertTrue(stage.outboundDepthMax() >= 1 && stage.outboundDepthMax() <= 8);
    }

    /** Nothing may pass unchecked, so an exception on the thread is a fail-stop and the order goes nowhere. */
    @Test
    void anExceptionIsAFailStop() {
        start(1_024, 0L, () -> {
            throw new IllegalStateException("broken reference");
        }, RiskStage.Waiting.UNPARK);
        assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, wide(), PX, 0L)));
        publish(limit(1L, Side.BUY, PX, 1L));
        await("the fail-stop", () -> !fatals.isEmpty());
        assertEquals("broken reference", fatals.get(0).getMessage());
        assertEquals(-1L, inbound.getCursor());
    }

    /** A parked stage is woken by the publish, not by its 1 ms bound alone; no command is ever missed. */
    @Test
    void aParkedStageWakesForEveryCommand() {
        start(0L);
        OrderGateway gateway = new OrderGateway(stage, () -> 1L, NewOrderAdmission.ALWAYS);
        for (int i = 1; i <= 50; i++) {
            LockSupport.parkNanos(3_000_000L);   // long enough that the stage has parked
            gateway.onFrame(integration.FixMessages.limit(i, '1', "100.00", 1));
            long expected = i - 1L;
            await("command " + i, () -> inbound.getCursor() == expected);
        }
        assertEquals(1, stage.queueDepthMax());
    }

    @Test
    void whatIsWaitingPassesBeforeAStop() {
        start(0L);
        for (int i = 1; i <= 500; i++) publish(order(HOUSE, i, Side.BUY, PX, 1L, model.TimeInForce.GTC));
        settle();
        assertTrue(stage.stop(10_000L));
        assertEquals(499L, inbound.getCursor());
    }

    @Test
    void tradingNotPermittedIsCountedForTheEdge() {
        start(0L);
        stage.countNotPermitted();
        assertEquals(1L, stage.refused(RiskReason.TRADING_NOT_PERMITTED));
        assertEquals(RiskReason.values().length, stage.reasons().size());
        assertEquals(0L, stage.checked());
    }
}
