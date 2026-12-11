package market;

import event.L3EventType;
import model.Side;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The pure L3 book (P23-2): queue order, sizes, level removal and the divergence checks. */
class L3BookTest {

    private static final long PX = 1_500_000L;
    private static final long TICK = 100L;

    private static List<Long> refs(L3Book.Level level) {
        List<Long> out = new ArrayList<>();
        for (L3Book.Entry e : level.orders()) out.add(e.ref());
        return out;
    }

    private static L3Book.Level only(L3Book book, Side side) {
        assertEquals(1, book.levelCount(side));
        return book.sideLevels(side).iterator().next();
    }

    @Test
    void addsJoinTheBackOfTheirLevelInArrivalOrder() {
        L3Book book = new L3Book();
        book.add(5, Side.BUY, PX, 100);
        book.add(3, Side.BUY, PX, 200);
        book.add(9, Side.BUY, PX, 300);
        L3Book.Level level = only(book, Side.BUY);
        assertEquals(List.of(5L, 3L, 9L), refs(level));
        assertEquals(600, level.total());
        assertEquals(3, level.orderCount());
        assertEquals(600, book.size(Side.BUY, PX));
    }

    @Test
    void bidsAreBestFirstAndAsksAreBestFirst() {
        L3Book book = new L3Book();
        book.add(1, Side.BUY, PX - TICK, 10);
        book.add(2, Side.BUY, PX, 10);
        book.add(3, Side.SELL, PX + 2 * TICK, 10);
        book.add(4, Side.SELL, PX + TICK, 10);
        List<Long> bids = new ArrayList<>();
        for (L3Book.Level l : book.bidLevels()) bids.add(l.price());
        List<Long> asks = new ArrayList<>();
        for (L3Book.Level l : book.askLevels()) asks.add(l.price());
        assertEquals(List.of(PX, PX - TICK), bids);
        assertEquals(List.of(PX + TICK, PX + 2 * TICK), asks);
    }

    @Test
    void aPartialExecuteKeepsTheOrdersPlace() {
        L3Book book = new L3Book();
        book.add(1, Side.SELL, PX, 100);
        book.add(2, Side.SELL, PX, 100);
        book.execute(1, Side.SELL, PX, 40);
        L3Book.Level level = only(book, Side.SELL);
        assertEquals(List.of(1L, 2L), refs(level));
        assertEquals(60, book.order(1).qty());
        assertEquals(160, level.total());
    }

    @Test
    void anExecuteToZeroRemovesTheOrderWithNoDelete() {
        L3Book book = new L3Book();
        book.add(1, Side.SELL, PX, 100);
        book.add(2, Side.SELL, PX, 50);
        book.execute(1, Side.SELL, PX, 100);
        assertNull(book.order(1));
        assertEquals(List.of(2L), refs(only(book, Side.SELL)));
        assertEquals(1, book.orderCount());
    }

    @Test
    void anIcebergRefreshReAddsTheSameReferenceAtTheBack() {
        L3Book book = new L3Book();
        book.add(7, Side.BUY, PX, 10);    // the tip
        book.add(8, Side.BUY, PX, 30);
        book.apply(L3EventType.EXECUTE, 7, Side.BUY, PX, 10);
        book.apply(L3EventType.ADD, 7, Side.BUY, PX, 10);
        assertEquals(List.of(8L, 7L), refs(only(book, Side.BUY)));
        assertEquals(40, book.size(Side.BUY, PX));
    }

    @Test
    void aDeleteRemovesTheOrderAndAnEmptyLevelDisappears() {
        L3Book book = new L3Book();
        book.add(1, Side.BUY, PX, 100);
        book.add(2, Side.BUY, PX - TICK, 100);
        book.delete(1, Side.BUY, PX, 100);
        assertEquals(1, book.levelCount(Side.BUY));
        assertEquals(0, book.size(Side.BUY, PX));
        assertEquals(PX - TICK, only(book, Side.BUY).price());
    }

    @Test
    void aDeleteInTheMiddleKeepsTheOthersInOrder() {
        L3Book book = new L3Book();
        book.add(1, Side.SELL, PX, 1);
        book.add(2, Side.SELL, PX, 2);
        book.add(3, Side.SELL, PX, 3);
        book.delete(2, Side.SELL, PX, 2);
        assertEquals(List.of(1L, 3L), refs(only(book, Side.SELL)));
        assertEquals(4, only(book, Side.SELL).total());
    }

    @Test
    void resetEmptiesTheBook() {
        L3Book book = new L3Book();
        book.add(1, Side.BUY, PX, 1);
        book.add(2, Side.SELL, PX + TICK, 1);
        book.apply(L3EventType.RESET, -1, null, -1, -1);
        assertEquals(0, book.orderCount());
        assertEquals(0, book.levelCount(Side.BUY));
        assertEquals(0, book.levelCount(Side.SELL));
    }

    @Test
    void negativeStandInReferencesAreOrdinaryReferences() {
        L3Book book = new L3Book();
        book.add(-2, Side.BUY, PX, 5);
        book.add(-3, Side.BUY, PX, 6);
        assertEquals(List.of(-2L, -3L), refs(only(book, Side.BUY)));
        assertNotNull(book.order(-3));
    }

    @Test
    void anUnknownReferenceIsADivergence() {
        L3Book book = new L3Book();
        assertThrows(IllegalStateException.class, () -> book.execute(1, Side.BUY, PX, 1));
        assertThrows(IllegalStateException.class, () -> book.delete(1, Side.BUY, PX, 1));
    }

    @Test
    void aReferenceAddedTwiceIsADivergence() {
        L3Book book = new L3Book();
        book.add(1, Side.BUY, PX, 1);
        assertThrows(IllegalStateException.class, () -> book.add(1, Side.BUY, PX, 1));
        assertThrows(IllegalStateException.class, () -> book.add(2, Side.BUY, PX, 0));
        assertThrows(IllegalStateException.class, () -> book.add(3, null, PX, 1));
    }

    @Test
    void anExecuteLargerThanTheOrderOrAtTheWrongPlaceIsADivergence() {
        L3Book book = new L3Book();
        book.add(1, Side.BUY, PX, 10);
        assertThrows(IllegalStateException.class, () -> book.execute(1, Side.BUY, PX, 11));
        assertThrows(IllegalStateException.class, () -> book.execute(1, Side.BUY, PX, 0));
        assertThrows(IllegalStateException.class, () -> book.execute(1, Side.SELL, PX, 1));
        assertThrows(IllegalStateException.class, () -> book.execute(1, Side.BUY, PX + TICK, 1));
        assertEquals(10, book.order(1).qty(), "a refused change leaves the order as it was");
    }

    @Test
    void aDeleteOfADifferentSizeIsADivergence() {
        L3Book book = new L3Book();
        book.add(1, Side.BUY, PX, 10);
        assertThrows(IllegalStateException.class, () -> book.delete(1, Side.BUY, PX, 9));
        assertEquals(10, book.size(Side.BUY, PX));
    }

    @Test
    void theLevelViewsAreReadOnly() {
        L3Book book = new L3Book();
        book.add(1, Side.BUY, PX, 10);
        assertThrows(UnsupportedOperationException.class, () -> book.bidLevels().clear());
        assertThrows(UnsupportedOperationException.class, () -> only(book, Side.BUY).orders().clear());
    }
}
