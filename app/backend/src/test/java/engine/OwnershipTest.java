package engine;

import com.lmax.disruptor.RingBuffer;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.ExecutionEventType;
import event.OrderEvent;
import model.OrdType;
import model.Order;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static event.ExecutionEventType.*;
import static org.junit.jupiter.api.Assertions.*;

/** Cancels and client order ids belong to one participant (P24-4, D9). */
class OwnershipTest {

    private static final long A = 1_001L;
    private static final long B = 1_002L;
    private static final long PX = 1_500_000L;

    private final MatchingEngine engine = new MatchingEngine();
    private final RingBuffer<ExecutionEvent> ring = RingBuffer.createSingleProducer(new ExecutionEventFactory(), 1024);
    private final MatchingEngineHandler handler = new MatchingEngineHandler(engine, ring);
    private long seq;
    private long read;

    @BeforeEach
    void open() {
        engine.setExecutionListener(handler);
        Sessions.open(handler);
        read = ring.getCursor();
    }

    /** Applies the command as {@code participant} and gives back the events it caused. */
    private List<ExecutionEvent> as(long participant, OrderEvent e) {
        e.participantId = participant;
        handler.onCommand(e, ++seq);
        List<ExecutionEvent> out = new ArrayList<>();
        while (read < ring.getCursor()) out.add(ring.get(++read));
        return out;
    }

    private static void assertOne(List<ExecutionEvent> events, ExecutionEventType type, long orderId, long owner) {
        assertEquals(1, events.size());
        ExecutionEvent e = events.get(0);
        assertEquals(type, e.eventType);
        assertEquals(orderId, e.orderId);
        assertEquals(owner, e.ownerParticipantId);
    }

    /** Field by field, all a participant is told apart from the seq and time of the event. */
    private static String told(ExecutionEvent e) {
        return e.eventType + " " + e.rejectReason + " " + e.price + " " + e.filledQuantity + " " + e.remainingQuantity + " "
                + e.aggressorOrderId + " " + e.passiveOrderId + " " + e.aggressorSide + " " + e.aggressorParticipantId
                + " " + e.passiveParticipantId;
    }

    @Test
    void anothersOrderCannotBeCancelledAndTheRefusalTellsNothing() {
        assertOne(as(A, L3Rings.limit(7, Side.SELL, PX, 10, 1)), ORDER_ACCEPTED, 7, A);
        List<ExecutionEvent> foreign = as(B, L3Rings.cancel(8, 7, 2));
        assertOne(foreign, ORDER_REJECTED, 7, B);
        String answer = told(foreign.get(0));
        List<ExecutionEvent> unknown = as(B, L3Rings.cancel(9, 999, 2));
        assertOne(unknown, ORDER_REJECTED, 999, B);
        assertEquals(told(unknown.get(0)), answer, "the same answer as for an id that was never used");
        assertTrue(engine.hasOpenOrder(A, 7));
        assertEquals(PX, engine.getBestAsk());
        assertOne(as(A, L3Rings.cancel(10, 7, 3)), ORDER_CANCELLED, 7, A);
        assertEquals(-1, engine.getBestAsk());
    }

    @Test
    void anIdIsUniqueWithinAParticipantAndFreeToOthers() {
        assertOne(as(A, L3Rings.limit(7, Side.SELL, PX, 10, 1)), ORDER_ACCEPTED, 7, A);
        assertOne(as(A, L3Rings.limit(7, Side.SELL, PX + 100, 10, 2)), ORDER_REJECTED, 7, A);
        assertOne(as(B, L3Rings.limit(7, Side.SELL, PX + 200, 20, 3)), ORDER_ACCEPTED, 7, B);
        assertOne(as(B, L3Rings.cancel(8, 7, 4)), ORDER_CANCELLED, 7, B);
        assertTrue(engine.hasOpenOrder(A, 7), "the other 7 still rests");
        assertFalse(engine.hasOpenOrder(B, 7));
        assertOne(as(B, L3Rings.limit(7, Side.SELL, PX + 200, 20, 5)), ORDER_ACCEPTED, 7, B);
    }

    /** One id on both sides of a trade: each leaves the index as its own. */
    @Test
    void aTradeBetweenEqualIdsFreesTheRightOne() {
        as(A, L3Rings.limit(7, Side.SELL, PX, 10, 1));
        List<ExecutionEvent> fill = as(B, L3Rings.limit(7, Side.BUY, PX, 15, 2));
        assertEquals(List.of(ORDER_PARTIALLY_FILLED, ORDER_ACCEPTED), fill.stream().map(e -> e.eventType).toList());
        assertEquals(B, fill.get(0).aggressorParticipantId);
        assertEquals(A, fill.get(0).passiveParticipantId);
        assertFalse(engine.hasOpenOrder(A, 7));
        assertTrue(engine.hasOpenOrder(B, 7));
        assertOne(as(A, L3Rings.limit(7, Side.SELL, PX + 100, 1, 3)), ORDER_ACCEPTED, 7, A);
    }

    /** Two pegs of one id and one timestamp cross: the later NEW is the aggressor, whichever side it is on. */
    @Test
    void pegsThatTieOnTimeAndIdAreOrderedByArrival() {
        for (Side later : Side.values()) {
            Side earlier = later == Side.BUY ? Side.SELL : Side.BUY;
            as(A, L3Rings.newOrder(50, Side.BUY, PX - 100, 1, TimeInForce.GTC, 0, OrdType.LIMIT, 1));
            as(A, L3Rings.newOrder(7, earlier, -1, 5, TimeInForce.GTC, 0, OrdType.PEG_MID, 9));
            as(B, L3Rings.newOrder(7, later, -1, 5, TimeInForce.GTC, 0, OrdType.PEG_MID, 9));
            List<ExecutionEvent> cross = as(A, L3Rings.newOrder(51, Side.SELL, PX + 100, 1, TimeInForce.GTC, 0,
                    OrdType.LIMIT, 10));
            ExecutionEvent fill = cross.get(1);
            assertEquals(ORDER_FILLED, fill.eventType);
            assertEquals(B, fill.aggressorParticipantId);
            assertEquals(later, fill.aggressorSide);
            assertFalse(engine.hasOpenOrder(A, 7));
            assertFalse(engine.hasOpenOrder(B, 7));
            as(A, L3Rings.cancel(60, 50, 11));
            as(A, L3Rings.cancel(61, 51, 11));
        }
    }

    @Test
    void aRestoredBookKeepsBothOwnersOfOneId() {
        MatchingEngine restored = new MatchingEngine();
        restored.restoreResting(new Order(7, 1, Side.SELL, 10, PX, A), false);
        restored.restoreResting(new Order(7, 2, Side.SELL, 10, PX, B), false);
        assertThrows(IllegalStateException.class,
                () -> restored.restoreResting(new Order(7, 3, Side.SELL, 10, PX, A), false));
        assertFalse(restored.cancelOrder(1L, 7));
        assertTrue(restored.cancelOrder(B, 7));
        assertTrue(restored.hasOpenOrder(A, 7));
    }
}
