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
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static risk.RiskOrders.*;

/**
 * Admin requests on the stage's thread (P24-7a-2): halts and their cancels, holds, and the demo's resets. The test is
 * the gateway and, by hand, the engine; no database.
 */
class StageRequestTest {

    private static final long OTHER = 1002L;
    private static final long DEMO = 2L;

    private final List<Throwable> fatals = Collections.synchronizedList(new ArrayList<>());
    private final List<String> refusals = Collections.synchronizedList(new ArrayList<>());
    private final AtomicLong clock = new AtomicLong(1_000L);
    private final AtomicLong applied = new AtomicLong(Long.MAX_VALUE);
    private RingBuffer<OrderEvent> inbound;
    private RingBuffer<ExecutionEvent> outbound;
    private EventPoller<OrderEvent> engineSide;
    private RiskStage stage;
    private boolean stopped;

    private void start(int ring) {
        inbound = RingBuffer.createSingleProducer(new OrderEventFactory(), ring, new BusySpinWaitStrategy());
        outbound = RingBuffer.createSingleProducer(new ExecutionEventFactory(), ring, new BusySpinWaitStrategy());
        engineSide = inbound.newPoller();
        inbound.addGatingSequences(engineSide.getSequence());
        stage = new RiskStage(inbound, outbound, 0L, () -> PX, (c, t) -> fatals.add(t));
        stage.stampCancelsWith(clock::get);
        stage.paceCancelsWith(applied::get);
        stage.resetDemo(DEMO);
        stage.start();
    }

    private void load(long... firms) {
        for (long firm : firms) {
            assertTrue(stage.offer(new RiskUpdate.Open(firm, true, wide(), 1_000_000L * PX, 1_000_000L)));
        }
    }

    @AfterEach
    void stop() {
        if (stage != null && !stopped) {
            assertTrue(stage.stop(10_000L));
            assertTrue(fatals.isEmpty(), fatals::toString);
        }
    }

    private static void await(String what, BooleanSupplier done) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        for (int i = 0; !done.getAsBoolean(); i++) {
            if (System.nanoTime() > deadline) fail("timed out waiting for " + what);
            if (i < 20_000) Thread.onSpinWait(); else LockSupport.parkNanos(50_000L);
        }
    }

    private void publish(OrderEvent e) {
        stage.publish(e, (id, participant, reason) -> refusals.add(id + " " + participant + " " + reason));
    }

    private void settle() {
        await("the stage", stage::isDrained);
    }

    private static <T> T get(CompletableFuture<T> f) {
        try {
            return f.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private CompletableFuture<Integer> halt(long firm, long version, boolean halted) {
        CompletableFuture<Integer> answer = new CompletableFuture<>();
        assertTrue(stage.ask(new StageRequest.Status(firm, version, halted, answer)));
        return answer;
    }

    private StageRequest.HoldAnswer hold(long firm, UUID id, long cash, long quantity) {
        CompletableFuture<StageRequest.HoldAnswer> answer = new CompletableFuture<>();
        assertTrue(stage.ask(new StageRequest.Hold(firm, id, cash, quantity, answer)));
        return get(answer);
    }

    private LiveValues live(long firm) {
        CompletableFuture<LiveValues> answer = new CompletableFuture<>();
        assertTrue(stage.ask(new StageRequest.Live(firm, answer)));
        return get(answer);
    }

    private void event(ExecutionEventType type, long seq, long id, long owner, int date) {
        long s = outbound.next();
        ExecutionEvent e = outbound.get(s);
        e.eventType = type;
        e.commandSeq = seq;
        e.orderId = id;
        e.ownerParticipantId = owner;
        e.businessDate = date;
        e.filledQuantity = -1L;
        outbound.publish(s);
        await("the event", () -> outbound.getMinimumGatingSequence() >= s);
    }

    /** Answers NEW number {@code seq} as resting. */
    private void rest(long seq, long id, long owner) {
        event(ExecutionEventType.ORDER_ACCEPTED, seq, id, owner, -1);
    }

    private String at(long sequence) {
        OrderEvent e = inbound.get(sequence);
        return switch (e.eventType) {
            case CANCEL_ORDER -> "C" + e.originalOrderId + "/" + e.participantId;
            case NEW_ORDER -> "N" + e.orderId + "/" + e.participantId;
            default -> e.eventType.name();
        };
    }

    private List<String> forwarded() {
        List<String> out = new ArrayList<>();
        for (long s = 0; s <= inbound.getCursor(); s++) out.add(at(s));
        return out;
    }

    // ------------------------------------------------------------------ halts

    @Test
    void aHaltCancelsWhatIsOpenAndRefusesWhatFollows() {
        start(1_024);
        load(FIRM, OTHER);
        publish(limit(1L, Side.BUY, PX, 10L));
        OrderEvent iceberg = limit(2L, Side.SELL, PX + 100L, 50L);
        iceberg.maxFloor = 5L;
        publish(iceberg);
        publish(peg(FIRM, 3L, Side.BUY, 4L, TimeInForce.GTC));
        publish(order(OTHER, 1L, Side.BUY, PX, 10L, TimeInForce.GTC));
        settle();
        rest(1L, 1L, FIRM);
        rest(2L, 2L, FIRM);
        rest(3L, 3L, FIRM);
        rest(4L, 1L, OTHER);
        publish(limit(5L, Side.BUY, PX, 1L));                                      // in flight
        publish(order(FIRM, 6L, Side.BUY, PX, 1L, TimeInForce.IOC));               // never rests
        settle();
        CompletableFuture<Integer> done = halt(FIRM, 10L, true);
        publish(limit(7L, Side.BUY, PX, 1L));
        assertEquals(4, get(done));
        settle();
        List<String> sent = forwarded();
        assertEquals(10, sent.size(), sent::toString);
        assertEquals(List.of("C1/1001", "C2/1001", "C3/1001", "C5/1001"), sent.subList(6, 10).stream().sorted().toList());
        assertEquals("C5/1001", sent.get(9), "behind its NEW, and after what already rests");
        assertEquals(List.of("7 1001 PARTICIPANT_INACTIVE"), refusals);
        OrderEvent c = inbound.get(6L);
        assertEquals(List.of(-1L, 1_000L, -1L, -1L), List.of(c.traderId, c.timestamp, c.price, c.quantity));
        assertEquals(c.originalOrderId, c.orderId);
        assertNull(c.side);
        assertEquals(0, get(halt(FIRM, 10L, true)), "again: none is cancelled twice");
        assertEquals("OFF", stage.state(), "no loader, as with sign-in not enforced");
        publish(order(OTHER, 2L, Side.BUY, PX, 1L, TimeInForce.GTC));
        settle();
        assertEquals("N2/1002", at(10L));
    }

    @Test
    void anOrderThatEndedMeanwhileIsSkippedAndAHaltWorksWithoutAnAccount() {
        start(1_024);
        load(FIRM);
        publish(limit(1L, Side.BUY, PX, 10L));
        settle();
        rest(1L, 1L, FIRM);
        event(ExecutionEventType.ORDER_CANCELLED, 2L, 1L, FIRM, -1);
        assertEquals(0, get(halt(FIRM, 1L, true)));
        assertEquals(0, get(halt(777L, 2L, true)));
        publish(order(777L, 1L, Side.BUY, PX, 1L, TimeInForce.GTC));
        settle();
        assertEquals(List.of("1 777 PARTICIPANT_INACTIVE"), refusals, "not RISK_UNAVAILABLE");
        assertTrue(live(777L).halted());
    }

    /** F1: whatever order they arrive in, the newest committed status holds. */
    @Test
    void anOlderStatusChangesNothing() {
        start(1_024);
        load(FIRM);
        get(halt(FIRM, 20L, true));
        get(halt(FIRM, 19L, false));
        assertTrue(stage.offer(new RiskUpdate.Status(FIRM, 18L, false)));
        settle();
        assertTrue(live(FIRM).halted());
        get(halt(FIRM, 21L, false));
        assertFalse(live(FIRM).halted());
        assertTrue(stage.offer(new RiskUpdate.Status(FIRM, 20L, true)));
        assertFalse(live(FIRM).halted());
        publish(limit(1L, Side.BUY, PX, 1L));
        settle();
        assertEquals(List.of("N1/1001"), forwarded());
    }

    /** A reactivation waits for the cancels before it, so no order of after it can be among them. */
    @Test
    void aReactivationWaitsForTheCancelsBeforeIt() {
        start(1_024);
        load(FIRM);
        for (int i = 1; i <= 200; i++) publish(limit(i, Side.BUY, PX, 1L));
        settle();
        CompletableFuture<Integer> halted = halt(FIRM, 1L, true);
        CompletableFuture<Integer> lifted = halt(FIRM, 2L, false);
        assertEquals(200, get(halted));
        assertEquals(0, get(lifted));
        publish(limit(201L, Side.BUY, PX, 1L));
        settle();
        List<String> sent = forwarded();
        assertEquals(401, sent.size());
        assertEquals("N201/1001", sent.get(400));
        assertEquals(200, sent.subList(200, 400).stream().filter(s -> s.startsWith("C")).distinct().count());
        assertTrue(refusals.isEmpty());
    }

    /** The next batch waits for the engine, not for room in the ring, so commands do not queue behind the whole list. */
    @Test
    void theNextBatchWaitsForTheEngineAndCommandsDoNot() {
        start(1_024);
        load(FIRM);
        for (int i = 1; i <= 70; i++) publish(limit(i, Side.BUY, PX, 1L));
        settle();
        for (int i = 1; i <= 70; i++) rest(i, i, FIRM);
        applied.set(70L);
        CompletableFuture<Integer> answer = halt(FIRM, 1L, true);
        await("the first batch", () -> inbound.getCursor() == 70L + 32L - 1L);
        for (int i = 1; i <= 20; i++) {   // each goes straight out, and none lets a further CANCEL through
            publish(order(HOUSE, 1_000L + i, Side.SELL, PX, 1L, model.TimeInForce.GTC));
            long at = 101L + i;
            await("a house order", () -> inbound.getCursor() == at);
            assertEquals(HOUSE, inbound.get(at).participantId);
        }
        assertFalse(answer.isDone());
        applied.set(101L);   // one short of the batch's last
        get(liveLater());
        assertEquals(121L, inbound.getCursor());
        applied.set(102L);
        await("the second batch", () -> inbound.getCursor() == 121L + 32L);
        assertFalse(answer.isDone());
        applied.set(154L);
        assertEquals(70, get(answer));
        assertEquals(159L, inbound.getCursor());
    }

    private CompletableFuture<LiveValues> liveLater() {
        CompletableFuture<LiveValues> answer = new CompletableFuture<>();
        assertTrue(stage.ask(new StageRequest.Live(FIRM, answer)));
        return answer;
    }

    /**
     * The ring to the engine is full while a long list goes out and other commands wait. They get a turn after every
     * 32 cancels, no cancel pushes their time forward, and nothing deadlocks.
     */
    @Test
    void aLongListWithAFullRingSharesTheWayAndNeverPushesTimeForward() throws Exception {
        start(8);
        load(FIRM);
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        List<Long> times = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean hold = new AtomicBoolean();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong seq = new AtomicLong();
        Thread engine = new Thread(() -> {
            try {
                while (!stop.get()) {
                    if (hold.get()) {
                        LockSupport.parkNanos(100_000L);
                        continue;
                    }
                    engineSide.poll((e, sequence, end) -> {
                        long command = seq.incrementAndGet();
                        boolean fresh = e.eventType == OrderEventType.NEW_ORDER;
                        seen.add((fresh ? "N" : "C") + (fresh ? e.orderId : e.originalOrderId) + "/" + e.participantId);
                        times.add(e.timestamp);
                        for (int i = 0; i < 3; i++) {   // the first is the answer, the others only fill the ring
                            long s = outbound.next();
                            ExecutionEvent out = outbound.get(s);
                            out.eventType = fresh ? ExecutionEventType.ORDER_ACCEPTED : ExecutionEventType.ORDER_CANCELLED;
                            out.commandSeq = i == 0 ? command : 0L;
                            out.orderId = i == 0 ? (fresh ? e.orderId : e.originalOrderId) : -1L;
                            out.ownerParticipantId = e.participantId;
                            outbound.publish(s);
                        }
                        return !hold.get();
                    });
                }
            } catch (Throwable t) {
                fatals.add(t);
            }
        }, "test-engine");
        engine.setDaemon(true);
        engine.start();
        int orders = 500;
        for (int i = 1; i <= orders; i++) publish(limit(i, Side.BUY, PX, 1L));
        settle();
        await("the engine", () -> seq.get() == orders);

        hold.set(true);
        clock.set(1_000_000L);   // far ahead of what is queued behind
        for (int i = 1; i <= 20; i++) {
            OrderEvent house = order(HOUSE, 9_000L + i, Side.BUY, PX, 1L, TimeInForce.GTC);
            house.timestamp = 100L + i;
            publish(house);
        }
        await("a full ring", () -> inbound.remainingCapacity() == 0L);
        CompletableFuture<Integer> done = halt(FIRM, 1L, true);   // the other house orders are queued before it
        assertFalse(done.isDone());
        hold.set(false);
        assertEquals(orders, get(done));
        settle();
        await("the engine", () -> seq.get() == 2L * orders + 20L);
        stop.set(true);
        engine.join(10_000L);
        assertTrue(fatals.isEmpty(), fatals::toString);
        List<String> after = seen.subList(orders, seen.size());
        assertEquals(orders, after.stream().filter(s -> s.startsWith("C")).distinct().count());
        int run = 0;
        int house = 0;
        for (String s : after) {
            run = s.startsWith("C") ? run + 1 : 0;
            if (s.startsWith("N")) house++;
            assertTrue(run <= RiskStage.CANCELS_PER_TURN || house == 20 || house == 0, "a run of " + run);
        }
        assertEquals(20, house);
        long newest = 0L;
        for (int i = orders; i < seen.size(); i++) {
            if (seen.get(i).startsWith("N")) {
                assertTrue(times.get(i) >= newest, "a cancel before it was stamped later");
            }
            newest = Math.max(newest, times.get(i));
        }
    }

    // ------------------------------------------------------------------ holds

    @Test
    void aHoldComesOutOfWhatIsFreeUntilItsEntryOrItsRelease() {
        start(1_024);
        assertTrue(stage.offer(new RiskUpdate.Open(FIRM, true, wide(), 10L * PX, 10L)));
        publish(limit(1L, Side.BUY, PX, 4L));
        publish(limit(2L, Side.SELL, PX, 3L));
        settle();
        UUID cash = UUID.randomUUID();
        assertEquals(StageRequest.HoldAnswer.INSUFFICIENT_BUYING_POWER, hold(FIRM, cash, 7L * PX, 0L), "4 are reserved");
        assertEquals(StageRequest.HoldAnswer.HELD, hold(FIRM, cash, 6L * PX, 0L));
        assertEquals(StageRequest.HoldAnswer.ALREADY_HELD, hold(FIRM, cash, 6L * PX, 0L));
        assertEquals(StageRequest.HoldAnswer.ID_REUSED, hold(FIRM, cash, 5L * PX, 0L));
        assertEquals(6L * PX, live(FIRM).heldCash(), "held once");
        assertEquals(StageRequest.HoldAnswer.INSUFFICIENT_BUYING_POWER, hold(FIRM, UUID.randomUUID(), 1L, 0L));
        UUID shares = UUID.randomUUID();
        assertEquals(StageRequest.HoldAnswer.INSUFFICIENT_POSITION, hold(FIRM, shares, 0L, 8L), "3 are offered");
        assertEquals(StageRequest.HoldAnswer.HELD, hold(FIRM, shares, 0L, 7L));
        publish(limit(3L, Side.BUY, PX, 1L));
        publish(limit(4L, Side.SELL, PX, 1L));
        settle();
        assertEquals(List.of("3 1001 BUYING_POWER", "4 1001 INSUFFICIENT_POSITION"), refusals);

        assertTrue(stage.offer(new RiskUpdate.Ledger(FIRM, 20261102, -6L * PX, 0L, cash)));
        LiveValues v = live(FIRM);
        assertEquals(List.of(4L * PX, 0L, 0L), List.of(v.cash(), v.heldCash(), v.buyingPower()), "in one step");
        assertTrue(stage.ask(new StageRequest.Release(shares)));
        assertTrue(stage.ask(new StageRequest.Release(shares)));
        v = live(FIRM);
        assertEquals(List.of(10L, 0L), List.of(v.position(), v.heldQuantity()));
        assertEquals(StageRequest.HoldAnswer.UNAVAILABLE, hold(OTHER, UUID.randomUUID(), 1L, 0L));
    }

    /** Never both: for any interleaving, what was withdrawn and what was bid for together fit the cash. */
    @Test
    void aWithdrawalRacingABuyIsNeverPaidTwice() throws Exception {
        start(1_024);
        Random random = new Random(7L);
        int won = 0;
        int races = 2_000;
        StageRequest.Hold[] next = new StageRequest.Hold[1];
        AtomicLong go = new AtomicLong();
        AtomicLong asked = new AtomicLong();
        AtomicLong delay = new AtomicLong();
        Thread admin = new Thread(() -> {
            for (long i = 1; i <= races; i++) {
                while (go.get() < i) Thread.onSpinWait();
                for (long k = delay.get(); k > 0; k--) Thread.onSpinWait();
                stage.ask(next[0]);
                asked.set(i);
            }
        }, "test-admin");
        admin.setDaemon(true);
        admin.start();
        for (int i = 1; i <= races; i++) {
            long firm = 10_000L + i;
            assertTrue(stage.offer(new RiskUpdate.Open(firm, true, wide(), 10L * PX, 0L)));
            settle();
            CompletableFuture<StageRequest.HoldAnswer> answer = new CompletableFuture<>();
            next[0] = new StageRequest.Hold(firm, UUID.randomUUID(), 10L * PX, 0L, answer);
            delay.set(random.nextInt(60));
            int mine = random.nextInt(60);
            int before = refusals.size();
            long round = i;
            go.set(i);
            for (int k = mine; k > 0; k--) Thread.onSpinWait();
            publish(order(firm, 1L, Side.BUY, PX, 10L, TimeInForce.GTC));
            await("the request", () -> asked.get() == round);
            settle();
            boolean held = get(answer) == StageRequest.HoldAnswer.HELD;
            boolean bought = refusals.size() == before;
            assertTrue(held ^ bought, "round " + i + ": held " + held + ", bought " + bought);
            if (i % 500 == 0) engineSide.poll((e, s, end) -> true);
            if (held) won++;
        }
        assertTrue(won > 0 && won < races, "both orders of arrival: " + won);
        System.out.println("StageRequestTest: " + races + " races, the withdrawal won " + won);
    }

    // ------------------------------------------------------------------ the demo

    /** Amendment h: more than a batch, all before the close, with the close's own time. */
    @Test
    void theDemosOrdersAreAllCancelledBeforeTheCloseAndItWaitsForItsClearing() {
        start(1_024);
        load(DEMO, FIRM);
        event(ExecutionEventType.SESSION_OPENED, 0L, -1L, -1L, 20261102);
        for (int i = 1; i <= 100; i++) publish(order(DEMO, i, Side.BUY, PX, 1L, TimeInForce.GTC));
        publish(limit(1L, Side.BUY, PX, 1L));
        settle();
        for (int i = 1; i <= 60; i++) rest(i, i, DEMO);
        OrderEvent close = session(OrderEventType.SESSION_CLOSE, 20261102);
        close.timestamp = 555L;
        publish(close);
        publish(order(DEMO, 200L, Side.BUY, PX, 1L, TimeInForce.GTC));
        publish(limit(2L, Side.BUY, PX, 1L));
        settle();
        List<String> sent = forwarded();
        assertEquals(100, sent.subList(101, 201).stream().filter(s -> s.endsWith("/2") && s.startsWith("C")).distinct().count());
        assertEquals(List.of("SESSION_CLOSE", "N2/1001"), sent.subList(201, 203));
        for (long s = 101; s <= 201; s++) assertEquals(555L, inbound.get(s).timestamp);
        assertEquals(List.of("200 2 DEMO_RESET"), refusals);
        assertTrue(stage.offer(new RiskUpdate.Cleared(DEMO, 20261102, 0L, 0L)));
        publish(order(DEMO, 201L, Side.BUY, PX, 1L, TimeInForce.GTC));
        settle();
        assertEquals("N201/2", at(203L));
    }

    @Test
    void aPauseWaitsForTheLastOrderAndEndsWithItsEntries() {
        start(1_024);
        load(DEMO);
        event(ExecutionEventType.SESSION_OPENED, 0L, -1L, -1L, 20261102);
        publish(order(DEMO, 1L, Side.BUY, PX, 1L, TimeInForce.GTC));
        settle();
        rest(1L, 1L, DEMO);
        UUID id = UUID.randomUUID();
        CompletableFuture<StageRequest.PauseAnswer> answer = new CompletableFuture<>();
        assertTrue(stage.ask(new StageRequest.PauseDemo(id, answer)));
        await("its cancel", () -> inbound.getCursor() == 1L);
        CompletableFuture<StageRequest.PauseAnswer> second = new CompletableFuture<>();
        assertTrue(stage.ask(new StageRequest.PauseDemo(UUID.randomUUID(), second)));
        assertEquals(StageRequest.PauseAnswer.Outcome.IN_PROGRESS, get(second).outcome());
        assertFalse(answer.isDone(), "the order is still open");
        event(ExecutionEventType.ORDER_CANCELLED, 2L, 1L, DEMO, -1);
        LiveValues v = get(answer).values();
        assertEquals(1_000_000L * PX, v.cash());
        assertTrue(v.quiet());

        publish(order(DEMO, 2L, Side.BUY, PX, 1L, TimeInForce.GTC));
        UUID entry = UUID.randomUUID();
        assertTrue(stage.ask(new StageRequest.ResumeDemo(UUID.randomUUID(), List.of())), "not this pause");
        assertTrue(stage.ask(new StageRequest.ResumeDemo(id, List.of(entry))));
        settle();
        publish(order(DEMO, 3L, Side.BUY, PX, 1L, TimeInForce.GTC));
        settle();
        assertEquals(List.of("2 2 DEMO_RESET", "3 2 DEMO_RESET"), refusals, "until its entry is applied");
        assertTrue(stage.offer(new RiskUpdate.Ledger(DEMO, 20261102, PX, 0L, entry)));
        publish(order(DEMO, 4L, Side.BUY, PX, 1L, TimeInForce.GTC));
        settle();
        assertEquals("N4/2", at(2L));
    }

    /** Amendment c. Neither reset lifts a suspension. */
    @Test
    void aSuspendedDemoStaysHaltedThroughBothResets() {
        start(1_024);
        load(DEMO);
        event(ExecutionEventType.SESSION_OPENED, 0L, -1L, -1L, 20261102);
        get(halt(DEMO, 1L, true));
        UUID id = UUID.randomUUID();
        CompletableFuture<StageRequest.PauseAnswer> answer = new CompletableFuture<>();
        assertTrue(stage.ask(new StageRequest.PauseDemo(id, answer)));
        assertEquals(StageRequest.PauseAnswer.Outcome.PAUSED, get(answer).outcome());
        assertTrue(stage.ask(new StageRequest.ResumeDemo(id, List.of())));
        publish(session(OrderEventType.SESSION_CLOSE, 20261102));
        settle();
        assertTrue(stage.offer(new RiskUpdate.Cleared(DEMO, 20261102, 0L, 0L)));
        publish(order(DEMO, 1L, Side.BUY, PX, 1L, TimeInForce.GTC));
        settle();
        assertEquals(List.of("1 2 PARTICIPANT_INACTIVE"), refusals);
    }

    @Test
    void theHouseAndOtherFirmsAreNotCancelledAtAClose() {
        start(1_024);
        load(FIRM);
        publish(limit(1L, Side.BUY, PX, 1L));
        publish(order(HOUSE, 2L, Side.BUY, PX, 1L, TimeInForce.GTC));
        publish(session(OrderEventType.SESSION_CLOSE, 20261102));
        settle();
        assertEquals(List.of("N1/1001", "N2/1", "SESSION_CLOSE"), forwarded());
    }

    // ------------------------------------------------------------------ failures and bounds (amendment e)

    @Test
    void aRequestThatThrowsBeforeAChangeIsAnsweredAndTradingGoesOn() {
        start(1_024);
        load(FIRM);
        stage.seam((request, changed) -> {
            if (!changed && request instanceof StageRequest.Hold) throw new IllegalStateException("early");
        });
        CompletableFuture<StageRequest.HoldAnswer> answer = new CompletableFuture<>();
        assertTrue(stage.ask(new StageRequest.Hold(FIRM, UUID.randomUUID(), 1L, 0L, answer)));
        ExecutionException e = assertThrows(ExecutionException.class, () -> answer.get(10, TimeUnit.SECONDS));
        assertEquals("early", e.getCause().getMessage());
        assertEquals(0L, live(FIRM).heldCash());
        publish(limit(1L, Side.BUY, PX, 1L));
        settle();
        assertEquals(List.of("N1/1001"), forwarded());
        assertTrue(fatals.isEmpty());
    }

    @Test
    void aRequestThatThrowsAfterAChangeIsAFailStop() {
        start(1_024);
        load(FIRM);
        stage.seam((request, changed) -> {
            if (changed && request instanceof StageRequest.Hold) throw new IllegalStateException("late");
        });
        assertTrue(stage.ask(new StageRequest.Hold(FIRM, UUID.randomUUID(), 1L, 0L, new CompletableFuture<>())));
        await("the fail-stop", () -> !fatals.isEmpty());
        assertEquals("late", fatals.get(0).getMessage());
        stage.stop(1_000L);
        stopped = true;
    }

    @Test
    void aFullQueueSaysSo() {
        inbound = RingBuffer.createSingleProducer(new OrderEventFactory(), 8);
        outbound = RingBuffer.createSingleProducer(new ExecutionEventFactory(), 8);
        stage = new RiskStage(inbound, outbound, 0L, () -> PX, (c, t) -> fatals.add(t));   // not started
        stopped = true;
        for (int i = 0; i < RiskStage.REQUEST_QUEUE; i++) assertTrue(stage.ask(new StageRequest.Release(UUID.randomUUID())));
        assertFalse(stage.ask(new StageRequest.Release(UUID.randomUUID())));
        RiskDesk desk = new RiskDesk(stage, null, true, "ASML");
        assertEquals("BUSY", assertThrows(RiskDesk.Unavailable.class, () -> desk.live(FIRM)).getMessage());
    }
}
