package engine;

import com.lmax.disruptor.RingBuffer;
import event.BookSnapshotEvent;
import event.BookSnapshotEventFactory;
import event.ExecutionEvent;
import event.ExecutionEventFactory;
import event.ExecutionEventType;
import event.L3Event;
import event.L3EventFactory;
import event.L3EventType;
import event.OrderEvent;
import event.OrderEventType;
import model.OrdType;
import model.Side;
import model.TimeInForce;

import java.util.ArrayList;
import java.util.List;

/**
 * Test support for P23-1: a handler on three consumer-less rings (execution, BOOK, L3), read back
 * synchronously by sequence, so a test sees every event in publish order with no thread. With no
 * gating sequence the producer never waits. The execution and L3 rings are large enough that no test
 * wraps them; the BOOK ring is small, because each slot holds {@link #BOOK_LEVELS} levels a side, so a
 * test that reads BOOKs drains them after every command (one BOOK each).
 */
final class L3Rings {

    static final int RING = 1 << 16;
    static final int BOOK_LEVELS = 1_000;
    static final int BOOK_RING = 64;

    final MatchingEngine engine;
    final RingBuffer<ExecutionEvent> outbound = RingBuffer.createSingleProducer(new ExecutionEventFactory(), RING);
    final RingBuffer<BookSnapshotEvent> books =
            RingBuffer.createSingleProducer(new BookSnapshotEventFactory(BOOK_LEVELS), BOOK_RING);
    final RingBuffer<L3Event> l3;
    final MatchingEngineHandler handler;

    private long execRead;
    private long bookRead;
    private long l3Read;

    L3Rings() {
        this(new MatchingEngine());
    }

    L3Rings(MatchingEngine engine) {
        this(engine, true);
    }

    /** {@code withL3} false: the three-ring handler, no L3 ring (the production wiring until P23-2). */
    L3Rings(MatchingEngine engine, boolean withL3) {
        this.engine = engine;
        this.l3 = withL3 ? RingBuffer.createSingleProducer(new L3EventFactory(), RING) : null;
        this.handler = new MatchingEngineHandler(engine, outbound, books, l3);
        engine.setExecutionListener(handler);
    }

    /** One L3 event, copied out of its slot. */
    record L3(L3EventType type, long ref, Side side, long price, long qty, long tradeId, long execSeq,
              int businessDate, long timestamp, long commandSeq) {
    }

    /** A command and the inbound seq it is journaled at. */
    record Cmd(OrderEvent event, long seq) {
    }

    /** One execution event, the fields these tests read. */
    record Exec(long seq, ExecutionEventType type, long orderId, long passiveOrderId, long tradeId, long commandSeq) {
    }

    /** One BOOK, every level of both sides (the slot holds up to {@link #BOOK_LEVELS}). */
    record Book(long lastSeq, List<long[]> bids, List<long[]> asks) {
    }

    /** Every L3 event published since the last call. */
    List<L3> l3() {
        List<L3> out = new ArrayList<>();
        long cursor = l3.getCursor();
        for (long s = l3Read; s <= cursor; s++) {
            L3Event e = l3.get(s);
            out.add(new L3(e.type, e.ref, e.side, e.price, e.qty, e.tradeId, e.execSeq, e.businessDate,
                    e.timestamp, e.commandSeq));
        }
        l3Read = cursor + 1;
        return out;
    }

    /** Every execution event published since the last call. */
    List<Exec> execs() {
        List<Exec> out = new ArrayList<>();
        long cursor = outbound.getCursor();
        for (long s = execRead; s <= cursor; s++) {
            ExecutionEvent e = outbound.get(s);
            out.add(new Exec(e.seq, e.eventType, e.orderId, e.passiveOrderId, e.tradeId, e.commandSeq));
        }
        execRead = cursor + 1;
        return out;
    }

    /** Every execution event published since the last call, every field, as text. */
    List<String> execFields() {
        List<String> out = new ArrayList<>();
        long cursor = outbound.getCursor();
        for (long s = execRead; s <= cursor; s++) {
            ExecutionEvent e = outbound.get(s);
            out.add(e.seq + " " + e.eventType + " " + e.orderId + " " + e.tradeId + " " + e.price + " "
                    + e.filledQuantity + " " + e.remainingQuantity + " " + e.aggressorOrderId + " " + e.passiveOrderId
                    + " " + e.aggressorSide + " " + e.aggressorParticipantId + " " + e.passiveParticipantId + " "
                    + e.businessDate + " " + e.timestamp + " " + e.commandSeq);
        }
        execRead = cursor + 1;
        return out;
    }

    /** Every BOOK published since the last call; at most {@link #BOOK_RING} may be pending. */
    List<Book> books() {
        List<Book> out = new ArrayList<>();
        long cursor = books.getCursor();
        if (cursor - bookRead >= BOOK_RING) throw new IllegalStateException("BOOK ring wrapped: drain after each command");
        for (long s = bookRead; s <= cursor; s++) {
            BookSnapshotEvent b = books.get(s);
            out.add(new Book(b.lastSeq, levels(b.bidPrices, b.bidQtys, b.bidLevelCount),
                    levels(b.askPrices, b.askQtys, b.askLevelCount)));
        }
        bookRead = cursor + 1;
        return out;
    }

    private static List<long[]> levels(long[] prices, long[] qtys, int count) {
        List<long[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) out.add(new long[] {prices[i], qtys[i]});
        return out;
    }

    // --- commands, every field written as the gateway does ---

    static OrderEvent limit(long id, Side side, long price, long qty, long ts) {
        return newOrder(id, side, price, qty, TimeInForce.GTC, 0, OrdType.LIMIT, ts);
    }

    static OrderEvent newOrder(long id, Side side, long price, long qty, TimeInForce tif, long maxFloor,
                               OrdType ordType, long ts) {
        OrderEvent e = new OrderEvent();
        e.eventType = OrderEventType.NEW_ORDER;
        e.participantId = 1L;
        e.orderId = id;
        e.side = side;
        e.ordType = ordType;
        e.tif = tif;
        e.price = (ordType == OrdType.PEG_MID) ? -1L : price;
        e.quantity = qty;
        e.maxFloor = maxFloor;
        e.timestamp = ts;
        e.originalOrderId = -1L;
        e.clearSessionFields();
        return e;
    }

    static OrderEvent cancel(long id, long origId, long ts) {
        OrderEvent e = new OrderEvent();
        e.eventType = OrderEventType.CANCEL_ORDER;
        e.participantId = 1L;
        e.orderId = id;
        e.price = -1L;
        e.quantity = -1L;
        e.maxFloor = 0L;
        e.originalOrderId = origId;
        e.timestamp = ts;
        e.clearSessionFields();
        return e;
    }
}
