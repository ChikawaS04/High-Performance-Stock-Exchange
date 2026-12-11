package engine;

import engine.L3Rings.Book;
import engine.L3Rings.L3;
import model.OrdType;
import model.Prices;
import model.Side;
import model.TimeInForce;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static engine.L3Rings.cancel;
import static engine.L3Rings.newOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P23-2 (D6): the builder's book ({@link market.L3Book}) fed the engine's L3 events has, after every
 * command, the same size at every price as the engine's own L2 (the BOOK published for that command).
 * Randomised mixed flow with fixed seeds: limits, icebergs, pegs, IOC, FOK, cancels and a business-date
 * roll, on a 1,000-level BOOK so no level is cut.
 */
class L3BookL2PropertyTest {

    private static final long PX = 1_500_000L;
    private static final long TICK = Prices.TICK;

    @ParameterizedTest
    @ValueSource(longs = {21, 22, 23})
    void l3SizesPerPriceEqualL2AfterEveryCommand(long seed) {
        L3Rings v = new L3Rings();
        v.handler.beginReplay(0);
        v.handler.endReplay(false);
        Sessions.open(v.handler);
        market.L3Book book = new market.L3Book();
        apply(book, v.l3());
        v.books();

        Random random = new Random(seed);
        List<Long> ids = new ArrayList<>();
        long seq = 0;
        long ts = 1;
        int compared = 0;
        int maxOrders = 0;
        for (long id = 1; id <= 2_000; id++) {
            int roll = random.nextInt(100);
            if (id == 1_000) {
                v.handler.onCommand(Sessions.closeCommand(Sessions.BUSINESS_DATE, ts++), ++seq);
                check(book, v, ++compared);
                v.handler.onCommand(Sessions.openCommand(Sessions.BUSINESS_DATE + 1, ts++), ++seq);
                check(book, v, ++compared);
            }
            if (roll < 15 && !ids.isEmpty()) {
                v.handler.onCommand(cancel(id, ids.get(random.nextInt(ids.size())), ts++), ++seq);
            } else {
                Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
                long price = PX + (random.nextInt(21) - 10) * TICK;
                int qty = 1 + random.nextInt(400);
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
            check(book, v, ++compared);
            maxOrders = Math.max(maxOrders, book.orderCount());
        }
        assertTrue(compared > 2_000);
        assertTrue(maxOrders > 20, "the flow built a real book: " + maxOrders);
    }

    private static void apply(market.L3Book book, List<L3> events) {
        for (L3 e : events) book.apply(e.type(), e.ref(), e.side(), e.price(), e.qty());
    }

    private static void check(market.L3Book book, L3Rings v, int n) {
        apply(book, v.l3());
        List<Book> books = v.books();
        assertEquals(1, books.size(), "one BOOK per command");
        Book b = books.get(0);
        assertSide(b.bids(), book, Side.BUY, n);
        assertSide(b.asks(), book, Side.SELL, n);
    }

    private static void assertSide(List<long[]> l2, market.L3Book book, Side side, int n) {
        assertEquals(l2.size(), book.levelCount(side), side + " level count after command " + n);
        int i = 0;
        for (market.L3Book.Level level : book.sideLevels(side)) {
            long[] expected = l2.get(i++);
            assertEquals(expected[0], level.price(), side + " price after command " + n);
            assertEquals(expected[1], level.total(), side + " size at " + expected[0] + " after command " + n);
            long sum = 0;
            for (market.L3Book.Entry o : level.orders()) sum += o.qty();
            assertEquals(level.total(), sum, "the level total is the sum of its orders");
        }
    }
}
