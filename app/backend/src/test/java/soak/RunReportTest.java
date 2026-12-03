package soak;

import org.junit.jupiter.api.Test;
import participant.Bots;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The observer and the report together, fed synthetic venue frames. */
class RunReportTest {

    private static final long OPEN = 10_000_000L;
    private static final long S = RunReport.SECOND;
    private static final long MAKER = Bots.Owner.MAKER.base() + 1;
    private static final long TREND = Bots.Owner.TREND.base() + 1;

    private static String book(long t, int bidLevels, int askLevels) {
        StringBuilder b = new StringBuilder("{\"type\":\"BOOK\",\"bestBid\":")
                .append(bidLevels > 0 ? OPEN - 200 : -1).append(",\"bestAsk\":").append(askLevels > 0 ? OPEN + 200 : -1)
                .append(",\"bids\":[");
        for (int i = 0; i < bidLevels; i++) b.append(i == 0 ? "" : ",").append('[').append(OPEN - 200 - 100L * i).append(",100]");
        b.append("],\"asks\":[");
        for (int i = 0; i < askLevels; i++) b.append(i == 0 ? "" : ",").append('[').append(OPEN + 200 + 100L * i).append(",100]");
        return b.append("],\"lastSeq\":0,\"timestamp\":").append(t).append('}').toString();
    }

    private static String accepted(long seq, long t, long id, long qty) {
        return "{\"type\":\"EXEC\",\"seq\":" + seq + ",\"execType\":\"ORDER_ACCEPTED\",\"orderId\":" + id
                + ",\"tradeId\":-1,\"price\":" + (OPEN - 200) + ",\"filledQuantity\":0,\"remainingQuantity\":" + qty
                + ",\"aggressorOrderId\":-1,\"passiveOrderId\":-1,\"aggressorSide\":null,\"side\":\"BUY\",\"timestamp\":" + t + "}";
    }

    private static String fill(long seq, long t, long price, long qty) {
        return "{\"type\":\"EXEC\",\"seq\":" + seq + ",\"execType\":\"ORDER_FILLED\",\"orderId\":" + TREND
                + ",\"tradeId\":1,\"price\":" + price + ",\"filledQuantity\":" + qty + ",\"remainingQuantity\":0"
                + ",\"aggressorOrderId\":" + TREND + ",\"passiveOrderId\":" + MAKER + ",\"aggressorSide\":\"SELL\""
                + ",\"timestamp\":" + t + "}";
    }

    private static SoakObserver observed() {
        SoakObserver o = new SoakObserver(OPEN);
        o.onFrame(book(0, 10, 10));
        o.onFrame(accepted(1, S, MAKER, 300));
        o.onFrame(fill(2, 30 * S, OPEN - 100, 50));
        o.onFrame(book(60 * S, 0, 10));
        o.onFrame(book(61 * S, 10, 10));
        return o;
    }

    private static Map<Bots.Owner, SoakValues.Limit> limits() {
        Map<Bots.Owner, SoakValues.Limit> l = new EnumMap<>(Bots.Owner.class);
        l.put(Bots.Owner.MAKER, new SoakValues.Limit(Bots.Owner.MAKER, 8_500, 100));
        l.put(Bots.Owner.TREND, new SoakValues.Limit(Bots.Owner.TREND, 1_500, 50));
        return l;
    }

    private static RunReport.Header header() {
        return new RunReport.Header("baseline", false, 1, 1, 2, List.of("BOTS_MAKER_LEVELS=10"), "BotSettings{...}",
                "ExchangeConfig{port=18080}");
    }

    private static Map<Bots.Owner, StatusCheck.Status> statuses(long makerPos) {
        return Map.of(Bots.Owner.MAKER, new StatusCheck.Status(makerPos, 2), Bots.Owner.TREND, new StatusCheck.Status(-50, 2));
    }

    @Test
    void metricsAndTargetsComeFromTheFramesOverTheWindow() {
        SoakObserver o = observed();
        assertEquals(0, o.formedNanos());
        RunReport.Result r = RunReport.compute(header(), o, 0, 120 * S, limits(), 10, statuses(50), List.of(), true);
        assertTrue(r.valid(), r.invalidReasons().toString());
        Map<String, Double> m = r.metrics();
        assertEquals(1.0, m.get("drift.maxAbs.ticks"));
        assertEquals(-1.0, m.get("drift.end.ticks"));
        assertEquals(1000.0, m.get("empty.bid.longest.ms"));
        assertEquals(1.0, m.get("empty.bid.gaps"));
        assertEquals(0.0, m.get("empty.ask.longest.ms"));
        assertEquals(10.0, m.get("levels.bid.p50"));
        assertEquals(1000.0, m.get("size.bid.p50"));
        assertEquals(1.0, m.get("trades.total"));
        assertEquals(50.0, m.get("maker.passiveBought"));
        assertEquals(50.0, m.get("bot.maker.position.end"));
        assertEquals(-50.0, m.get("bot.trend.position.end"));
        assertEquals(100.0, m.get("maker.restingShare.p50.pct"));
        assertEquals(3.0 / 120, m.get("book.framesPerSecond"), 1e-12);
        assertTrue(r.targets().all());
        assertEquals(4, r.positionsCsv().size());       // header, then minutes 0, 1 and 2
        assertEquals("1,9999900,50,-50", r.positionsCsv().get(2));
        assertEquals(122, r.bookCsv().size());          // header, then seconds 0 to 120
    }

    @Test
    void theMarkdownIsStableAndShowsTheValuesAndTheCrossCheck() {
        RunReport.Result r = RunReport.compute(header(), observed(), 0, 120 * S, limits(), 10, statuses(50), List.of(), true);
        List<String> md = RunReport.markdown(r);
        assertEquals(md, RunReport.markdown(r));
        assertTrue(md.get(0).startsWith("# Soak run 1, seed 1 (baseline)"));
        assertTrue(md.contains("BOTS_MAKER_LEVELS=10"));
        assertTrue(md.stream().anyMatch(l -> l.startsWith("Run: VALID")));
        assertTrue(md.contains("| MAKER | 50 | 2 | 50 | yes |"));
    }

    @Test
    void aStatusMismatchMakesTheRunInvalid() {
        RunReport.Result r = RunReport.compute(header(), observed(), 0, 120 * S, limits(), 10, statuses(49), List.of(), true);
        assertFalse(r.valid());
        assertTrue(r.invalidReasons().get(0).startsWith("MAKER: STATUS position 49"));
        assertTrue(RunReport.markdown(r).stream().anyMatch(l -> l.contains("**INVALID**")));
    }

    @Test
    void aSeqGapABusyPortOrARunnerProblemMakesTheRunInvalid() {
        SoakObserver o = observed();
        o.onFrame(fill(5, 70 * S, OPEN, 10));   // seq 3 and 4 never arrived
        RunReport.Result r = RunReport.compute(header(), o, 0, 120 * S, limits(), 10,
                Map.of(Bots.Owner.MAKER, new StatusCheck.Status(50, 2), Bots.Owner.TREND, new StatusCheck.Status(-50, 2)),
                List.of("the bots exited with code 1"), false);
        assertFalse(r.valid());
        assertTrue(r.invalidReasons().contains("the bots exited with code 1"));
        assertTrue(r.invalidReasons().contains("observer saw 1 EXEC seq gap(s)"));
        assertTrue(r.invalidReasons().contains("port 18080 was still in use at the end"));
    }

    @Test
    void aScreeningRunSaysSoOnEveryVerdict() {
        RunReport.Header h = new RunReport.Header("tune", true, 2, 3, 30, List.of(), "", "");
        RunReport.Result r = RunReport.compute(h, observed(), 0, 120 * S, limits(), 10, statuses(50), List.of(), true);
        List<String> md = RunReport.markdown(r);
        assertTrue(md.get(0).contains("screening, not a verdict"));
        List<String> verdicts = md.stream().filter(l -> l.matches("\\| T\\d .*")).toList();
        assertEquals(5, verdicts.size());
        assertTrue(verdicts.stream().allMatch(l -> l.contains("(screening)")));
    }
}
