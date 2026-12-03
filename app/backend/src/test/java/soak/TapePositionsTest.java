package soak;

import model.Side;
import org.junit.jupiter.api.Test;
import participant.Bots;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class TapePositionsTest {

    private static final long MAKER = Bots.Owner.MAKER.base() + 1;
    private static final long TREND = Bots.Owner.TREND.base() + 1;
    private static final long NOISE = Bots.Owner.NOISE.base() + 1;
    private static final long NOISE_2 = Bots.Owner.NOISE.base() + 2;
    private static final long TERMINAL = 1_800_000_000_000L;   // a person's id, below every bot block

    @Test
    void aggressorMovesWithItsSideAndPassiveTheOtherWay() {
        TapePositions t = new TapePositions();
        t.onFill(1, 10, 50, Side.SELL, TREND, MAKER);    // trend sells 50 into the maker's bid
        assertEquals(-50, t.position(Bots.Owner.TREND));
        assertEquals(50, t.position(Bots.Owner.MAKER));
        t.onFill(2, 20, 30, Side.BUY, TREND, MAKER);     // trend buys 30 from the maker's offer
        assertEquals(-20, t.position(Bots.Owner.TREND));
        assertEquals(20, t.position(Bots.Owner.MAKER));
        assertEquals(2, t.fills());
    }

    @Test
    void aNonBotSideMovesNoBotAndASelfTradeNetsToZero() {
        TapePositions t = new TapePositions();
        t.onFill(1, 10, 40, Side.BUY, TERMINAL, MAKER);
        assertEquals(-40, t.position(Bots.Owner.MAKER));
        t.onFill(2, 20, 25, Side.BUY, NOISE, NOISE_2);
        assertEquals(0, t.position(Bots.Owner.NOISE));
    }

    @Test
    void aFillWithNoSideOrNoQuantityIsIgnoredAsTheBotsIgnoreIt() {
        TapePositions t = new TapePositions();
        t.onFill(1, 10, 40, null, TREND, MAKER);
        t.onFill(2, 20, 0, Side.BUY, TREND, MAKER);
        assertEquals(0, t.position(Bots.Owner.TREND));
        assertEquals(0, t.fills());
    }

    @Test
    void positionAsOfASeqCountsOnlyFillsUpToIt() {
        TapePositions t = new TapePositions();
        t.onFill(5, 10, 100, Side.BUY, TREND, MAKER);
        t.onFill(9, 20, 100, Side.BUY, TREND, MAKER);
        t.onFill(9, 20, 50, Side.BUY, TREND, MAKER);     // a second fill in the same seq
        assertEquals(0, t.positionAsOfSeq(Bots.Owner.TREND, 4));
        assertEquals(100, t.positionAsOfSeq(Bots.Owner.TREND, 8));
        assertEquals(250, t.positionAsOfSeq(Bots.Owner.TREND, 9));
        assertEquals(250, t.positionAsOfSeq(Bots.Owner.TREND, 1_000));
        assertEquals(100, t.series(Bots.Owner.TREND).valueAt(15));
    }

    @Test
    void makerFillsAreSplitByPassiveAndAggressiveAndBySideInsideTheWindow() {
        TapePositions t = new TapePositions();
        t.onFill(1, 10, 70, Side.SELL, TREND, MAKER);   // maker's bid hit: passive bought
        t.onFill(2, 20, 30, Side.BUY, NOISE, MAKER);    // maker's offer lifted: passive sold
        t.onFill(3, 30, 20, Side.BUY, MAKER, NOISE);    // maker aggressive buy
        t.onFill(4, 99, 5, Side.SELL, MAKER, NOISE);    // outside the window
        assertArrayEquals(new long[] {70, 30, 20, 0}, t.makerFills(0, 50));
    }
}
