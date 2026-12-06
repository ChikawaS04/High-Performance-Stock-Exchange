package participant;

import model.Side;
import model.TimeInForce;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static participant.Fixtures.OPEN;
import static participant.Fixtures.cancelled;
import static participant.Fixtures.cancels;
import static participant.Fixtures.fill;
import static participant.Fixtures.news;
import static participant.Fixtures.position;
import static participant.Fixtures.print;
import static participant.Fixtures.ticks;
import static participant.Fixtures.view;

class MeanReversionStrategyTest {

    private static MeanReversionStrategy revert() {
        return new MeanReversionStrategy(MeanReversionStrategy.Config.defaults(OPEN),
                new Bots.IdSequence(Bots.Owner.REVERT));
    }

    @Test
    void nearFairItDoesNothing() {
        MeanReversionStrategy m = revert();
        assertTrue(m.onTick(view(OPEN - ticks(1), OPEN + ticks(1), -1), 1_000).isEmpty());
        m.onExec(print(OPEN + ticks(3)));
        assertTrue(m.onTick(view(OPEN + ticks(2), OPEN + ticks(4), OPEN + ticks(3)), 2_000).isEmpty());
    }

    @Test
    void aSellOffBringsABidOneTickInsideTheTouch() {
        MeanReversionStrategy m = revert();
        long last = OPEN - ticks(10);
        m.onExec(print(last));
        List<Action> out = m.onTick(view(OPEN - ticks(11), OPEN - ticks(9), last), 1_000);
        assertEquals(1, out.size());
        Action a = out.get(0);
        assertEquals(Side.BUY, a.side());
        assertEquals(TimeInForce.GTC, a.tif());
        assertEquals(OPEN - ticks(10), a.priceUnits());
        assertEquals(100, a.qty(), "one step of 6 ticks");

        assertTrue(m.onTick(view(OPEN - ticks(10), OPEN - ticks(9), last), 2_000).isEmpty(), "already working");
    }

    @Test
    void aBiggerMoveFadesBiggerAndAOneTickSpreadIsJoined() {
        MeanReversionStrategy m = revert();
        long last = OPEN + ticks(19);
        m.onExec(print(last));
        Action a = m.onTick(view(OPEN + ticks(19), OPEN + ticks(20), last), 1_000).get(0);
        assertEquals(Side.SELL, a.side());
        assertEquals(OPEN + ticks(20), a.priceUnits(), "no room inside a one-tick spread: join the offer");
        assertEquals(300, a.qty(), "three steps");
    }

    @Test
    void whenPriceComesBackItWithdrawsTheFadeAndClosesWhatItHolds() {
        MeanReversionStrategy m = revert();
        m.onExec(print(OPEN - ticks(10)));
        Action bid = m.onTick(view(OPEN - ticks(11), OPEN - ticks(9), OPEN - ticks(10)), 1_000).get(0);
        m.onExec(fill(9L, bid.clOrdId(), Side.SELL, bid.priceUnits(), 40, 0));   // partly filled
        assertEquals(40, m.ownForTest().position());

        for (int i = 0; i < 5; i++) m.onExec(print(OPEN));
        List<Action> out = m.onTick(view(OPEN - ticks(1), OPEN + ticks(1), OPEN), 2_000);
        assertEquals(List.of(bid.clOrdId()), cancels(out).stream().map(Action::origClOrdId).toList());
        Action close = news(out).get(0);
        assertEquals(Side.SELL, close.side());
        assertEquals(OPEN + ticks(1), close.priceUnits(), "rests at the offer");
        assertEquals(40, close.qty());
    }

    @Test
    void itWaitsForAnInFlightCancelBeforePostingAgain() {
        MeanReversionStrategy m = revert();
        m.onExec(print(OPEN - ticks(10)));
        Action bid = m.onTick(view(OPEN - ticks(11), OPEN - ticks(9), OPEN - ticks(10)), 1_000).get(0);
        for (int i = 0; i < 5; i++) m.onExec(print(OPEN));
        assertEquals(1, m.onTick(view(OPEN - ticks(1), OPEN + ticks(1), OPEN), 2_000).size(), "only the cancel");

        m.onExec(print(OPEN - ticks(12)));
        assertTrue(m.onTick(view(OPEN - ticks(13), OPEN - ticks(11), OPEN - ticks(12)), 3_000).isEmpty(),
                "the old bid is not confirmed cancelled yet");
        m.onExec(cancelled(bid.clOrdId()));
        assertEquals(Side.BUY, m.onTick(view(OPEN - ticks(13), OPEN - ticks(11), OPEN - ticks(12)), 4_000)
                .get(0).side());
    }

    @Test
    void sessionCloseCancelsTheFade() {
        MeanReversionStrategy m = revert();
        m.onExec(print(OPEN - ticks(10)));
        Action bid = m.onTick(view(OPEN - ticks(11), OPEN - ticks(9), OPEN - ticks(10)), 1_000).get(0);
        assertEquals(List.of(bid.clOrdId()), m.onSessionClose().stream().map(Action::origClOrdId).toList());
    }

    // --- P22-3: fair value anchored to the open, take path, hold and time stop, F1 replace ----------

    private static MeanReversionStrategy revert(MeanReversionStrategy.Config c) {
        return new MeanReversionStrategy(c, new Bots.IdSequence(Bots.Owner.REVERT));
    }

    private static MarketView around(long last) {
        return view(last - ticks(1), last + ticks(1), last);
    }

    @Test
    void theFairValueIsTheOpenAndFollowsANewDaysOpen() {
        MeanReversionStrategy m = revert();
        for (int i = 0; i < 400; i++) m.onExec(print(OPEN - ticks(10)));   // the EMA has caught up
        assertEquals(-10.0, m.deviationTicks(), 1e-9, "fair stays at the open however long the drift");

        m.onAnchor(OPEN - ticks(20));
        assertEquals(OPEN - ticks(20), m.anchor());
        assertEquals(10.0, m.deviationTicks(), 1e-9);
        Action a = news(m.onTick(around(OPEN - ticks(10)), 1_000)).get(0);
        assertEquals(Side.SELL, a.side(), "above the new open: fade the rise");

        m.onAnchor(OPEN + 1);   // off the tick: ignored
        assertEquals(OPEN - ticks(20), m.anchor());
    }

    @Test
    void farFromFairItAlsoTakesAClipOncePerInterval() {
        MeanReversionStrategy m = revert();
        long last = OPEN - ticks(20);
        m.onExec(print(last));
        List<Action> out = m.onTick(around(last), 1_000);
        Action take = out.stream().filter(a -> a.tif() == TimeInForce.IOC).findFirst().orElseThrow();
        assertEquals(Side.BUY, take.side());
        assertEquals(last + ticks(1), take.priceUnits(), "at the offer");
        assertEquals(300, take.qty(), "the fade's size: three steps");
        assertEquals(1, news(out).stream().filter(a -> a.tif() == TimeInForce.GTC).count(), "the fade still rests");

        assertTrue(m.onTick(around(last), 2_000).stream().noneMatch(a -> a.tif() == TimeInForce.IOC),
                "at most once per requote interval");
        assertTrue(m.onTick(around(last), 5_000).stream().anyMatch(a -> a.tif() == TimeInForce.IOC));
    }

    @Test
    void insideTheTakeDistanceItOnlyRests() {
        MeanReversionStrategy m = revert();
        m.onExec(print(OPEN + ticks(17)));
        assertTrue(m.onTick(around(OPEN + ticks(17)), 1_000).stream().noneMatch(a -> a.tif() == TimeInForce.IOC));
    }

    @Test
    void fadesStopAtTheHoldLevel() {
        MeanReversionStrategy m = revert();
        assertEquals(1_600, m.holdLevel());
        m.onExec(position(Bots.Owner.REVERT, 1_400, OPEN));
        m.onExec(print(OPEN - ticks(30)));
        List<Action> out = m.onTick(around(OPEN - ticks(30)), 1_000);
        long bought = news(out).stream().mapToLong(Action::qty).sum();
        assertEquals(200, bought, "the fade and the take together fill only to 1,600: " + out);
    }

    @Test
    void heldAtTheLimitTheTimeStopExitsPassivelyAndAddsNothing() {
        MeanReversionStrategy m = revert();
        m.onExec(position(Bots.Owner.REVERT, 1_600, OPEN));
        long last = OPEN - ticks(30);
        m.onExec(print(last));
        MarketView book = around(last);

        assertTrue(m.onTick(book, 1_000).isEmpty(), "at the hold: no fade, no take");
        assertTrue(m.onTick(book, 120_999).isEmpty(), "still holding");

        List<Action> out = m.onTick(book, 121_000);
        assertTrue(m.exiting());
        assertEquals(1, out.size(), "one exit order, no take: " + out);
        Action exit = out.get(0);
        assertEquals(Side.SELL, exit.side());
        assertEquals(TimeInForce.GTC, exit.tif());
        assertEquals(book.bestAsk(), exit.priceUnits(), "rests at its own touch, never through the bid");
        assertEquals(400, exit.qty());

        m.onExec(fill(9L, exit.clOrdId(), Side.BUY, exit.priceUnits(), 400, 0));
        assertEquals(1_200, m.ownForTest().position());
        out = m.onTick(book, 122_000);
        assertTrue(m.exiting(), "below the hold, still exiting to half");
        assertTrue(Fixtures.side(out, Side.BUY).isEmpty(), "nothing that adds while exiting: " + out);
        assertTrue(out.stream().noneMatch(a -> a.tif() == TimeInForce.IOC));
        Action second = news(out).get(0);
        assertEquals(Side.SELL, second.side());
        assertEquals(200, second.qty(), "no further than half the limit");

        m.onExec(fill(9L, second.clOrdId(), Side.BUY, second.priceUnits(), 200, 0));
        out = m.onTick(book, 123_000);
        assertTrue(!m.exiting(), "back at half: fading again");
        assertEquals(Side.BUY, news(out).get(0).side());
    }

    @Test
    void theTimeStopIsSymmetricWhenShort() {
        MeanReversionStrategy m = revert();
        m.onExec(position(Bots.Owner.REVERT, -1_600, OPEN));
        long last = OPEN + ticks(30);
        m.onExec(print(last));
        MarketView book = around(last);
        assertTrue(m.onTick(book, 1_000).isEmpty());
        Action exit = m.onTick(book, 121_000).get(0);
        assertEquals(Side.BUY, exit.side());
        assertEquals(book.bestBid(), exit.priceUnits());
        assertEquals(400, exit.qty());
    }

    @Test
    void aReplacementThatDoesNotFitWithTheCancelledOrderCountedWaitsForTheConfirmation() {
        MeanReversionStrategy.Config d = MeanReversionStrategy.Config.defaults(OPEN);
        MeanReversionStrategy m = revert(new MeanReversionStrategy.Config(OPEN, d.fairHalfLife(), d.entryTicks(),
                d.exitTicks(), d.qtyPerStep(), d.maxStepQty(), d.requoteIntervalMillis(), d.risk(), 0, 100, 1, 0));
        m.onExec(position(Bots.Owner.REVERT, 1_700, OPEN));
        long last = OPEN - ticks(18);
        m.onExec(print(last));
        Action bid = m.onTick(around(last), 1_000).get(0);
        assertEquals(300, bid.qty(), "1,700 + 300 is exactly the limit");

        long lower = OPEN - ticks(19);
        m.onExec(print(lower));
        List<Action> out = m.onTick(around(lower), 2_000);
        assertEquals(List.of(bid.clOrdId()), cancels(out).stream().map(Action::origClOrdId).toList());
        assertTrue(news(out).isEmpty(), "with the old bid still counted the new one would pass 2,000");
        assertTrue(m.onTick(around(lower), 3_000).isEmpty(), "waits for the confirmation");

        m.onExec(cancelled(bid.clOrdId()));
        Action again = m.onTick(around(lower), 4_000).get(0);
        assertEquals(Side.BUY, again.side());
        assertEquals(lower, again.priceUnits());
        assertEquals(300, again.qty());
    }

    @Test
    void theLegacyShapeKeepsTheEmaFairValueAndNoTake() {
        MeanReversionStrategy.Config d = MeanReversionStrategy.Config.defaults(OPEN);
        MeanReversionStrategy m = revert(new MeanReversionStrategy.Config(OPEN, d.fairHalfLife(), d.entryTicks(),
                d.exitTicks(), d.qtyPerStep(), d.maxStepQty(), d.requoteIntervalMillis(), d.risk()));
        for (int i = 0; i < 3_000; i++) m.onExec(print(OPEN - ticks(30)));
        assertEquals(0.0, m.deviationTicks(), 0.01, "the EMA has caught up: no deviation");
    }
}
