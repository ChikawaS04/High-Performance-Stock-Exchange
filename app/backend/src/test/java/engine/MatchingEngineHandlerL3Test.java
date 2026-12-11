package engine;

import com.lmax.disruptor.RingBuffer;
import engine.L3Rings.Book;
import engine.L3Rings.Exec;
import engine.L3Rings.L3;
import event.ExecutionEventType;
import event.L3Event;
import event.L3EventFactory;
import event.L3EventType;
import model.OrdType;
import model.Prices;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static engine.L3Rings.cancel;
import static engine.L3Rings.limit;
import static engine.L3Rings.newOrder;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The handler as the L3 ring's producer (P23-1): the public reference is the NEW's inbound seq (D2);
 * RESET is always the first L3 event, on a fresh start and on a restore (amendment c); nothing is
 * published during replay; every event carries the seq of the execution report of the same change
 * (amendment d), so a BOOK with lastSeq S equals the L3 book after every event with execSeq at most S;
 * no reset at the business-date roll (amendment b); every slot field is rewritten on every publish.
 */
class MatchingEngineHandlerL3Test {

    private static final long PX = 1_500_000L;
    private static final long TICK = Prices.TICK;

    /** A fresh journal: replay with nothing in it, as JournaledPipeline.runEngine does. */
    private static L3Rings freshVenue() {
        L3Rings v = new L3Rings();
        v.handler.beginReplay(0);
        v.handler.endReplay(false);
        Sessions.open(v.handler);
        return v;
    }

    @Test
    void theReferenceIsTheNewCommandsInboundSeq() {
        L3Rings v = freshVenue();
        v.l3();

        v.handler.onCommand(limit(11, Side.BUY, PX, 100, 1), 41);
        v.handler.onCommand(limit(12, Side.SELL, PX + TICK, 50, 2), 42);

        List<L3> l3 = v.l3();
        assertEquals(List.of(41L, 42L), l3.stream().map(L3::ref).toList());
        assertEquals(List.of(41L, 42L), l3.stream().map(L3::commandSeq).toList());
    }

    @Test
    void withNoJournalAReferenceIsStillUniquePerOrder() {
        L3Rings v = new L3Rings();
        Sessions.open(v.handler);

        v.handler.onCommand(limit(1, Side.BUY, PX, 10, 1));
        v.handler.onCommand(limit(2, Side.BUY, PX, 10, 2));

        List<L3> adds = v.l3().stream().filter(e -> e.type() == L3EventType.ADD).toList();
        assertEquals(2, adds.size());
        assertTrue(adds.get(0).ref() > 0 && adds.get(1).ref() > adds.get(0).ref());
    }

    @Test
    void onAFreshJournalResetIsTheFirstEvent() {
        L3Rings v = new L3Rings();
        Sessions.open(v.handler);
        v.handler.beginReplay(0);
        assertEquals(List.of(), v.l3(), "nothing before the end of replay");

        v.handler.endReplay(false);
        v.handler.onCommand(limit(1, Side.BUY, PX, 10, 5), 1);

        List<L3> l3 = v.l3();
        assertEquals(List.of(L3EventType.RESET, L3EventType.ADD), l3.stream().map(L3::type).toList());
        assertEquals(new L3(L3EventType.RESET, -1, null, -1, -1, -1, 0, Sessions.BUSINESS_DATE, 0, -1), l3.get(0));
    }

    @Test
    void onARestoreResetComesFirstThenTheRestingLitBookInQueueOrderAndNothingFromReplay() {
        // A restart replays the journal (here five commands; the snapshot path is in L3ReplayDeterminismTest).
        L3Rings v = new L3Rings();
        Sessions.open(v.handler);
        v.handler.beginReplay(Long.MAX_VALUE);
        v.handler.onCommand(limit(1, Side.BUY, PX, 10, 1), 1);
        v.handler.onCommand(limit(2, Side.BUY, PX, 20, 2), 2);
        v.handler.onCommand(newOrder(3, Side.SELL, -1, 5, TimeInForce.GTC, 0, OrdType.PEG_MID, 3), 3);
        v.handler.onCommand(limit(4, Side.SELL, PX + TICK, 30, 4), 4);
        v.handler.onCommand(cancel(5, 1, 5), 5);
        assertEquals(List.of(), v.l3(), "no L3 event during replay");

        v.handler.endReplay(true);

        List<L3> image = v.l3();
        long lastSeq = v.handler.getLastSeq();
        assertEquals(List.of(
                new L3(L3EventType.RESET, -1, null, -1, -1, -1, lastSeq, Sessions.BUSINESS_DATE, 5, -1),
                new L3(L3EventType.ADD, 2, Side.BUY, PX, 20, -1, lastSeq, Sessions.BUSINESS_DATE, 5, -1),
                new L3(L3EventType.ADD, 4, Side.SELL, PX + TICK, 30, -1, lastSeq, Sessions.BUSINESS_DATE, 5, -1)),
                image, "RESET, then the lit orders only (no peg), carrying the restored last seq");
    }

    @Test
    void aHandlerNeverPutThroughReplayPublishesTheImageBeforeItsFirstCommand() {
        L3Rings v = new L3Rings();
        Sessions.open(v.handler);

        v.handler.onCommand(limit(1, Side.BUY, PX, 10, 1), 1);
        v.handler.onCommand(limit(2, Side.BUY, PX, 10, 2), 2);

        assertEquals(List.of(L3EventType.RESET, L3EventType.ADD, L3EventType.ADD),
                v.l3().stream().map(L3::type).toList(), "one RESET only");
    }

    @Test
    void eachEventCarriesTheSeqOfTheReportOfTheSameChange() {
        L3Rings v = freshVenue();
        v.l3();
        v.handler.onCommand(newOrder(1, Side.SELL, PX, 300, TimeInForce.GTC, 100, OrdType.LIMIT, 1), 1);   // ACCEPTED
        v.handler.onCommand(limit(2, Side.SELL, PX, 50, 2), 2);                                            // ACCEPTED
        v.handler.onCommand(limit(3, Side.BUY, PX, 120, 3), 3);   // fill r1 (refresh), fill r2 partial
        v.handler.onCommand(cancel(4, 2, 4), 4);                  // CANCELLED
        v.handler.onCommand(cancel(5, 99, 5), 5);                 // REJECTED: no DELETE

        List<Exec> execs = v.execs();
        List<L3> l3 = v.l3();
        assertEquals(List.of("ACCEPTED 1", "ACCEPTED 2", "FILL 3 t1", "FILL 4 t2", "CANCELLED 5", "REJECTED 6"),
                execs.stream().map(MatchingEngineHandlerL3Test::exec).toList());
        assertEquals(List.of(
                "ADD r1 100 @1", "ADD r2 50 @2",
                "EXECUTE r1 100 t1 @3", "ADD r1 100 @3",     // the refresh's ADD carries its fill's seq
                "EXECUTE r2 20 t2 @4",
                "DELETE r2 30 @5"), l3.stream().map(MatchingEngineHandlerL3Test::l3).toList());
    }

    /**
     * A mixed flow (limits, icebergs, pegs, IOC, FOK, cancels, rejects, a session roll). For every BOOK
     * published, the L3 events with execSeq at most its lastSeq rebuild exactly its levels; every event
     * names an existing report of the matching kind.
     */
    @ParameterizedTest
    @ValueSource(longs = {11, 12, 13})
    void aBookWithLastSeqSEqualsTheL3BookAfterEveryEventUpToS(long seed) {
        L3Rings v = freshVenue();
        Random random = new Random(seed);
        List<Long> ids = new ArrayList<>();
        long seq = 0;
        long ts = 1;
        List<Exec> execs = new ArrayList<>();
        List<L3> l3 = new ArrayList<>();
        List<Book> books = new ArrayList<>();

        for (long id = 1; id <= 1_500; id++) {
            int roll = random.nextInt(100);
            if (id == 700) {
                v.handler.onCommand(Sessions.closeCommand(Sessions.BUSINESS_DATE, ts++), ++seq);
                v.handler.onCommand(Sessions.openCommand(Sessions.BUSINESS_DATE + 1, ts++), ++seq);
            }
            if (roll < 15 && !ids.isEmpty()) {
                v.handler.onCommand(cancel(id, ids.get(random.nextInt(ids.size())), ts++), ++seq);
            } else {
                Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
                long price = PX + (random.nextInt(11) - 5) * TICK;
                int qty = 1 + random.nextInt(300);
                TimeInForce tif = roll < 30 ? TimeInForce.IOC : roll < 35 ? TimeInForce.FOK : TimeInForce.GTC;
                if (roll >= 35 && roll < 45) {
                    v.handler.onCommand(newOrder(id, side, -1, qty, TimeInForce.GTC, 0, OrdType.PEG_MID, ts++), ++seq);
                } else if (roll >= 45 && roll < 60 && qty > 1) {
                    v.handler.onCommand(newOrder(id, side, price, qty, TimeInForce.GTC, 1 + random.nextInt(qty - 1),
                            OrdType.LIMIT, ts++), ++seq);
                } else {
                    v.handler.onCommand(newOrder(id, side, price, qty, tif, 0, OrdType.LIMIT, ts++), ++seq);
                }
                ids.add(id);
            }
            execs.addAll(v.execs());
            l3.addAll(v.l3());
            books.addAll(v.books());
        }

        // Every L3 event names a report of the matching kind.
        for (L3 e : l3) {
            if (e.type() == L3EventType.RESET) continue;
            Exec report = execs.get((int) e.execSeq() - 1);
            assertEquals(e.execSeq(), report.seq());
            boolean ok = switch (e.type()) {
                case ADD -> report.type() == ExecutionEventType.ORDER_ACCEPTED
                        || (isFill(report.type()) && report.passiveOrderId() > 0);   // an iceberg refresh
                case EXECUTE -> isFill(report.type()) && report.tradeId() == e.tradeId();
                case DELETE -> report.type() == ExecutionEventType.ORDER_CANCELLED;
                default -> false;
            };
            assertTrue(ok, e + " names " + report);
        }

        // Every BOOK equals the L3 book after every event with execSeq <= its lastSeq.
        L3Book book = new L3Book();
        int next = 0;
        assertTrue(books.size() > 1_000);
        for (Book b : books) {
            while (next < l3.size() && l3.get(next).execSeq() <= b.lastSeq()) {
                book.apply(l3.get(next++));
            }
            assertLevels(b.bids(), book.levels(Side.BUY), "bids at lastSeq " + b.lastSeq());
            assertLevels(b.asks(), book.levels(Side.SELL), "asks at lastSeq " + b.lastSeq());
        }
        assertEquals(l3.size(), next, "every event was applied");
        assertEquals(1, l3.stream().filter(e -> e.type() == L3EventType.RESET).count(), "no reset at the date roll");
        assertTrue(l3.stream().anyMatch(e -> e.businessDate() == Sessions.BUSINESS_DATE + 1), "the new date is carried");
    }

    /**
     * P23-1 review b: wiring the L3 ring changes nothing on the execution stream. The same mixed flow
     * (limits, icebergs, pegs, IOC, FOK, cancels, a session roll) through a handler with the L3 ring and
     * through one without gives identical execution events, every field.
     */
    @ParameterizedTest
    @ValueSource(longs = {11, 12, 13})
    void theExecutionStreamIsIdenticalWithAndWithoutTheL3Ring(long seed) {
        L3Rings with = new L3Rings(new MatchingEngine(), true);
        L3Rings without = new L3Rings(new MatchingEngine(), false);
        for (L3Rings v : List.of(with, without)) {
            Sessions.open(v.handler);
            v.handler.beginReplay(0);
            v.handler.endReplay(false);
        }
        Random random = new Random(seed);
        List<String> withExecs = new ArrayList<>();
        List<String> withoutExecs = new ArrayList<>();
        long seq = 0;
        long ts = 1;
        for (long id = 1; id <= 1_500; id++) {
            List<engine.L3Rings.Cmd> cmds = new ArrayList<>();
            int roll = random.nextInt(100);
            if (id == 700) {
                cmds.add(new engine.L3Rings.Cmd(Sessions.closeCommand(Sessions.BUSINESS_DATE, ts++), ++seq));
                cmds.add(new engine.L3Rings.Cmd(Sessions.openCommand(Sessions.BUSINESS_DATE + 1, ts++), ++seq));
            }
            if (roll < 15 && id > 1) {
                cmds.add(new engine.L3Rings.Cmd(cancel(id, 1 + random.nextInt((int) id - 1), ts++), ++seq));
            } else {
                Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
                long price = PX + (random.nextInt(11) - 5) * TICK;
                int qty = 2 + random.nextInt(300);
                TimeInForce tif = roll < 30 ? TimeInForce.IOC : roll < 35 ? TimeInForce.FOK : TimeInForce.GTC;
                if (roll >= 35 && roll < 45) {
                    cmds.add(new engine.L3Rings.Cmd(newOrder(id, side, -1, qty, TimeInForce.GTC, 0, OrdType.PEG_MID, ts++), ++seq));
                } else if (roll >= 45 && roll < 60) {
                    cmds.add(new engine.L3Rings.Cmd(newOrder(id, side, price, qty, TimeInForce.GTC,
                            1 + random.nextInt(qty - 1), OrdType.LIMIT, ts++), ++seq));
                } else {
                    cmds.add(new engine.L3Rings.Cmd(newOrder(id, side, price, qty, tif, 0, OrdType.LIMIT, ts++), ++seq));
                }
            }
            for (engine.L3Rings.Cmd c : cmds) {
                with.handler.onCommand(c.event(), c.seq());
                without.handler.onCommand(c.event(), c.seq());
            }
            withExecs.addAll(with.execFields());
            withoutExecs.addAll(without.execFields());
            with.l3();
            with.books();
            without.books();
        }
        assertTrue(withExecs.size() > 2_000, "a flow worth comparing");
        assertEquals(withoutExecs, withExecs);
    }

    @Test
    void theBusinessDateIsCarriedAndTheRollPublishesNoL3Event() {
        L3Rings v = freshVenue();
        v.handler.onCommand(limit(1, Side.BUY, PX, 10, 1), 1);
        v.handler.onCommand(Sessions.closeCommand(Sessions.BUSINESS_DATE, 2), 2);
        v.handler.onCommand(cancel(3, 1, 3), 3);   // accepted while closed
        v.handler.onCommand(Sessions.openCommand(Sessions.BUSINESS_DATE + 1, 4), 4);
        v.handler.onCommand(limit(5, Side.BUY, PX, 10, 5), 5);

        assertEquals(List.of("RESET -1", "ADD " + Sessions.BUSINESS_DATE, "DELETE -1",
                "ADD " + (Sessions.BUSINESS_DATE + 1)),
                v.l3().stream().map(e -> e.type() + " " + e.businessDate()).toList());
    }

    @Test
    void everyFieldIsRewrittenOnEveryPublish() {
        // A one-slot ring: every event reuses the slot the previous one wrote.
        MatchingEngine engine = new MatchingEngine();
        RingBuffer<L3Event> ring = RingBuffer.createSingleProducer(new L3EventFactory(), 1);
        MatchingEngineHandler handler = new MatchingEngineHandler(engine, new L3Rings().outbound, null, ring);
        engine.setExecutionListener(handler);
        Sessions.open(handler);

        handler.onCommand(limit(1, Side.SELL, PX, 100, 1), 1);
        handler.onCommand(limit(2, Side.BUY, PX, 40, 2), 2);
        L3Event e = ring.get(ring.getCursor());
        assertEquals(L3EventType.EXECUTE, e.type);
        assertEquals(1, e.tradeId);

        handler.onCommand(cancel(3, 1, 3), 3);
        e = ring.get(ring.getCursor());
        assertEquals(L3EventType.DELETE, e.type);
        assertEquals(-1, e.tradeId, "a DELETE carries no trade id");
        assertEquals(60, e.qty);
        assertEquals(3, e.commandSeq);

        handler.beginReplay(0);
        handler.endReplay(false);
        e = ring.get(ring.getCursor());
        assertEquals(L3EventType.RESET, e.type);
        assertEquals(-1, e.ref);
        assertNull(e.side);
        assertEquals(-1, e.price);
        assertEquals(-1, e.qty);
        assertEquals(-1, e.tradeId);
        assertEquals(-1, e.commandSeq);
    }

    @Test
    void withNoL3RingTheEngineHasNoDisplayedListener() {
        MatchingEngine engine = new MatchingEngine();
        MatchingEngineHandler handler = new MatchingEngineHandler(engine, new L3Rings().outbound, null);
        engine.setExecutionListener(handler);
        Sessions.open(handler);

        handler.onCommand(limit(1, Side.SELL, PX, 100, 1), 1);
        handler.onCommand(cancel(2, 1, 2), 2);   // no L3 ring: the delete path must not hold anything

        handler.beginReplay(0);
        handler.endReplay(false);
        assertFalse(engine.hasOpenOrder(1), "the cancel went through with nothing held for L3");
    }

    private static boolean isFill(ExecutionEventType type) {
        return type == ExecutionEventType.ORDER_FILLED || type == ExecutionEventType.ORDER_PARTIALLY_FILLED;
    }

    private static String exec(Exec e) {
        return switch (e.type()) {
            case ORDER_ACCEPTED -> "ACCEPTED " + e.seq();
            case ORDER_FILLED, ORDER_PARTIALLY_FILLED -> "FILL " + e.seq() + " t" + e.tradeId();
            case ORDER_CANCELLED -> "CANCELLED " + e.seq();
            case ORDER_REJECTED -> "REJECTED " + e.seq();
            default -> e.type() + " " + e.seq();
        };
    }

    private static String l3(L3 e) {
        return e.type() + " r" + e.ref() + " " + e.qty() + (e.type() == L3EventType.EXECUTE ? " t" + e.tradeId() : "")
                + " @" + e.execSeq();
    }

    private static void assertLevels(List<long[]> book, List<long[]> l3, String what) {
        assertEquals(book.size(), l3.size(), what + ": level count");
        for (int i = 0; i < book.size(); i++) {
            assertArrayEquals(book.get(i), l3.get(i), what + ": level " + i);
        }
    }
}
