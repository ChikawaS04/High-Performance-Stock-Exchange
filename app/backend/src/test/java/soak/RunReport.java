package soak;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import participant.Bots;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One soak run's metrics (P22-1, D1 with the review decisions) and its files: report.md,
 * report.json, positions.csv (each bot per minute) and book.csv (per second). {@link #compute} is
 * pure over the observer's state; {@link #write} is the only I/O.
 */
public final class RunReport {

    public static final long SECOND = 1_000_000_000L;
    public static final long MINUTE = 60 * SECOND;

    /** What identifies a run, and what the harness saw around it. */
    public record Header(String label, boolean screening, int runIndex, long seed, int minutes,
                         List<String> values, String resolvedSettings, String venueConfig) { }

    /** The computed run. {@code metrics} keeps its insertion order for the reports. */
    public record Result(Header header, long windowStart, long windowEnd, Map<String, Double> metrics,
                         Targets targets, List<StatusCheck.Row> statusRows, List<String> invalidReasons,
                         boolean portFreeAtEnd, List<String> positionsCsv, List<String> bookCsv) {
        public boolean valid() {
            return invalidReasons.isEmpty();
        }
    }

    private RunReport() { }

    /**
     * @param limits        each enabled bot's limit and minimum order
     * @param makerLevels   the maker's configured levels per side (T5)
     * @param statuses      each bot's last STATUS line
     * @param problems      anything the runner already found wrong (a bot exit code, a timeout)
     */
    public static Result compute(Header header, SoakObserver obs, long windowStart, long windowEnd,
                                 Map<Bots.Owner, SoakValues.Limit> limits, int makerLevels,
                                 Map<Bots.Owner, StatusCheck.Status> statuses, List<String> problems,
                                 boolean portFreeAtEnd) {
        return compute(header, obs, windowStart, windowEnd, limits, makerLevels, statuses, Map.of(), problems,
                portFreeAtEnd);
    }

    /**
     * As above, with each bot's STATUS activity (P22-6): its gate refusals, and the NEWs and CANCELs it
     * sent per minute over the bots' whole run (totals at its last STATUS line over the lines logged).
     */
    public static Result compute(Header header, SoakObserver obs, long windowStart, long windowEnd,
                                 Map<Bots.Owner, SoakValues.Limit> limits, int makerLevels,
                                 Map<Bots.Owner, StatusCheck.Status> statuses,
                                 Map<Bots.Owner, StatusCheck.Activity> activity, List<String> problems,
                                 boolean portFreeAtEnd) {
        Map<String, Double> m = new LinkedHashMap<>();
        double minutes = (double) (windowEnd - windowStart) / MINUTE;

        PricePath.Summary p = obs.price.summary(windowStart, windowEnd, MINUTE);
        m.put("price.open", p.open() / 10_000.0);
        m.put("price.end", p.end() / 10_000.0);
        m.put("price.high", p.high() / 10_000.0);
        m.put("price.low", p.low() / 10_000.0);
        m.put("drift.maxAbs.ticks", PricePath.Summary.ticks(p.maxAbsDriftUnits()));
        m.put("drift.maxAbs.pct", p.percentOfOpen(p.maxAbsDriftUnits()));
        m.put("drift.end.ticks", PricePath.Summary.ticks(p.endDriftUnits()));
        m.put("drift.end.pct", p.percentOfOpen(p.endDriftUnits()));
        m.put("range.ticks", PricePath.Summary.ticks(p.rangeUnits()));
        m.put("range.pct", p.percentOfOpen(p.rangeUnits()));
        m.put("returns1m.stdDev.bp", p.returnStdDevBp());

        Gaps bidGaps = Gaps.of(obs.bidLevels.window(windowStart, windowEnd));
        Gaps askGaps = Gaps.of(obs.askLevels.window(windowStart, windowEnd));
        putGaps(m, "bid", bidGaps);
        putGaps(m, "ask", askGaps);
        StepSeries.Window both = obs.bothSides.window(windowStart, windowEnd);
        m.put("bothSides.pct", pct(both.timeWhere(v -> v == 1), both.durationNanos()));

        StepSeries.Window bidL = obs.bidLevels.window(windowStart, windowEnd);
        StepSeries.Window askL = obs.askLevels.window(windowStart, windowEnd);
        putPercentiles(m, "levels.bid", bidL);
        putPercentiles(m, "levels.ask", askL);
        putPercentiles(m, "size.bid", obs.bidSize.window(windowStart, windowEnd));
        putPercentiles(m, "size.ask", obs.askSize.window(windowStart, windowEnd));
        m.put("levels.t5Threshold", Targets.levelsThreshold(makerLevels));

        Map<String, LimitTime> takers = new LinkedHashMap<>();
        LimitTime maker = null;
        for (SoakValues.Limit l : limits.values()) {
            StepSeries.Window pos = obs.tape.series(l.owner()).window(windowStart, windowEnd);
            LimitTime lt = LimitTime.of(pos, l.limit(), l.minOrder());
            String k = "bot." + l.owner().name().toLowerCase(Locale.ROOT);
            m.put(k + ".limit", (double) l.limit());
            m.put(k + ".minOrder", (double) l.minOrder());
            m.put(k + ".atLimit.pct", 100 * lt.atLimitFraction());
            m.put(k + ".pinned.pct", 100 * lt.pinnedFraction());
            m.put(k + ".aboveHalf.pct", 100 * lt.aboveHalfFraction());
            m.put(k + ".position.min", (double) pos.percentile(0));
            m.put(k + ".position.p50", (double) pos.percentile(0.5));
            m.put(k + ".position.max", (double) pos.percentile(1));
            m.put(k + ".position.end", (double) obs.tape.series(l.owner()).valueAt(windowEnd));
            if (l.taker()) takers.put(l.owner().name(), lt); else maker = lt;
            StatusCheck.Activity a = activity.get(l.owner());
            if (a != null) {
                m.put(k + ".gateRefused", (double) a.refused());
                m.put(k + ".sentNew.perMinute", a.perLine(a.sentNew()));
                m.put(k + ".sentCancel.perMinute", a.perLine(a.sentCancel()));
            }
        }

        long trades = obs.price.tradesBetween(windowStart, windowEnd);
        m.put("trades.total", (double) trades);
        m.put("trades.perMinute", minutes == 0 ? 0 : trades / minutes);
        long[] mf = obs.tape.makerFills(windowStart, windowEnd);
        m.put("maker.passiveBought", (double) mf[0]);
        m.put("maker.passiveSold", (double) mf[1]);
        m.put("maker.aggressiveBought", (double) mf[2]);
        m.put("maker.aggressiveSold", (double) mf[3]);
        StepSeries.Window share = obs.resting.makerShare().window(windowStart, windowEnd);
        m.put("maker.restingShare.p50.pct", share.percentile(0.5) / 10.0);

        SoakObserver.FrameStats f = obs.frames(windowStart, windowEnd);
        double secs = (double) (windowEnd - windowStart) / SECOND;
        m.put("book.framesPerSecond", secs == 0 ? 0 : f.count() / secs);
        m.put("book.bytes.mean", f.meanBytes());
        m.put("book.bytes.p95", (double) f.p95Bytes());
        m.put("book.bytes.max", (double) f.maxBytes());
        m.put("book.bytesPerSecond", secs == 0 ? 0 : f.totalBytes() / secs);

        LimitTime makerLt = maker != null ? maker
                : new LimitTime(1, 1, windowEnd - windowStart, 0, 0, 0);
        Targets targets = Targets.of(p, bidGaps, askGaps, makerLt, takers,
                bidL.percentile(0.5), askL.percentile(0.5), makerLevels);

        List<StatusCheck.Row> rows = StatusCheck.compare(limits.keySet(), statuses, obs.tape);
        List<String> invalid = new ArrayList<>(problems);
        for (StatusCheck.Row r : rows) {
            if (r.status() == null) {
                invalid.add(r.owner() + ": no STATUS line in the bots log");
            } else if (!r.matches()) {
                invalid.add(r.owner() + ": STATUS position " + r.status().position() + " at seq "
                        + r.status().lastSeq() + " but tape position " + r.tapePosition());
            }
        }
        if (obs.seqGaps() > 0) invalid.add("observer saw " + obs.seqGaps() + " EXEC seq gap(s)");
        if (obs.dropped()) invalid.add("observer connection dropped during the run");
        if (obs.badFrames() > 0) invalid.add("observer could not parse " + obs.badFrames() + " frame(s)");
        if (!portFreeAtEnd) invalid.add("port 18080 was still in use at the end");

        return new Result(header, windowStart, windowEnd, m, targets, rows, invalid, portFreeAtEnd,
                positionsCsv(obs, limits, windowStart, windowEnd), bookCsv(obs, windowStart, windowEnd));
    }

    private static void putGaps(Map<String, Double> m, String side, Gaps g) {
        m.put("empty." + side + ".gaps", (double) g.count());
        m.put("empty." + side + ".total.ms", g.totalNanos() / 1e6);
        m.put("empty." + side + ".longest.ms", g.longestNanos() / 1e6);
        m.put("empty." + side + ".flickers", (double) g.flickers());
    }

    private static void putPercentiles(Map<String, Double> m, String key, StepSeries.Window w) {
        m.put(key + ".p5", (double) w.percentile(0.05));
        m.put(key + ".p50", (double) w.percentile(0.5));
        m.put(key + ".p95", (double) w.percentile(0.95));
    }

    private static double pct(long part, long whole) {
        return whole == 0 ? 0 : 100.0 * part / whole;
    }

    static List<String> positionsCsv(SoakObserver obs, Map<Bots.Owner, SoakValues.Limit> limits, long start, long end) {
        List<String> out = new ArrayList<>();
        StringBuilder h = new StringBuilder("minute,last");
        for (Bots.Owner o : limits.keySet()) h.append(',').append(o.name().toLowerCase(Locale.ROOT));
        out.add(h.toString());
        for (long t = start, k = 0; t <= end; t += MINUTE, k++) {
            StringBuilder r = new StringBuilder().append(k).append(',').append(obs.price.priceAt(t));
            for (Bots.Owner o : limits.keySet()) r.append(',').append(obs.tape.series(o).valueAt(t));
            out.add(r.toString());
        }
        return out;
    }

    static List<String> bookCsv(SoakObserver obs, long start, long end) {
        List<String> out = new ArrayList<>();
        out.add("second,bestBid,bestAsk,bidLevels,askLevels,bidSize,askSize,last");
        for (long t = start, k = 0; t <= end; t += SECOND, k++) {
            out.add(k + "," + obs.bestBid.valueAt(t) + "," + obs.bestAsk.valueAt(t) + "," + obs.bidLevels.valueAt(t)
                    + "," + obs.askLevels.valueAt(t) + "," + obs.bidSize.valueAt(t) + "," + obs.askSize.valueAt(t)
                    + "," + obs.price.priceAt(t));
        }
        return out;
    }

    // --- files -----------------------------------------------------------------------------

    public static void write(Path dir, Result r) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve("report.md"), markdown(r), StandardCharsets.UTF_8);
        Files.write(dir.resolve("positions.csv"), r.positionsCsv(), StandardCharsets.UTF_8);
        Files.write(dir.resolve("book.csv"), r.bookCsv(), StandardCharsets.UTF_8);
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("label", r.header().label());
        json.put("screening", r.header().screening());
        json.put("run", r.header().runIndex());
        json.put("seed", r.header().seed());
        json.put("minutes", r.header().minutes());
        json.put("valid", r.valid());
        json.put("invalidReasons", r.invalidReasons());
        json.put("portFreeAtEnd", r.portFreeAtEnd());
        json.put("values", r.header().values());
        json.put("targets", Map.of("T1", r.targets().t1(), "T2", r.targets().t2(), "T3", r.targets().t3(),
                "T4", r.targets().t4(), "T5", r.targets().t5()));
        json.put("metrics", r.metrics());
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(dir.resolve("report.json").toFile(), json);
    }

    /** The report as markdown lines. Stable: the same result always renders the same text. */
    public static List<String> markdown(Result r) {
        Header h = r.header();
        List<String> out = new ArrayList<>();
        out.add("# Soak run " + h.runIndex() + ", seed " + h.seed() + " (" + h.label()
                + (h.screening() ? ", screening, not a verdict" : "") + ")");
        out.add("");
        out.add("Run: " + (r.valid() ? "VALID" : "**INVALID**") + ". Window: " + h.minutes()
                + " minutes from the first two-sided book. Port 18080 free at the end: "
                + (r.portFreeAtEnd() ? "yes" : "NO") + ".");
        for (String why : r.invalidReasons()) out.add("- INVALID: " + why);
        out.add("");
        out.add("## Values");
        out.add("");
        out.add("```");
        out.addAll(h.values());
        out.add("```");
        out.add("");
        out.add("Resolved: `" + h.resolvedSettings() + "`");
        out.add("");
        out.add("Venue: `" + h.venueConfig() + "`");
        out.add("");
        out.add("## Targets");
        out.add("");
        Targets t = r.targets();
        out.add("| Target | Result |");
        out.add("|---|---|");
        out.add("| T1 price within ±2% of the open | " + verdict(t.t1(), h) + " |");
        out.add("| T2 no side empty for more than 2 s | " + verdict(t.t2(), h) + " |");
        out.add("| T3 maker never at its hard limit | " + verdict(t.t3(), h) + " |");
        out.add("| T4 no taker pinned more than 10% of the run | " + verdict(t.t4(), h) + " |");
        out.add("| T5 median levels each side >= " + fmt(r.metrics().get("levels.t5Threshold")) + " | "
                + verdict(t.t5(), h) + " |");
        out.add("");
        out.add("## Tape cross-check");
        out.add("");
        out.add("| Bot | STATUS position | at seq | Tape position | Match |");
        out.add("|---|---|---|---|---|");
        for (StatusCheck.Row row : r.statusRows()) {
            out.add("| " + row.owner() + " | " + (row.status() == null ? "none" : row.status().position()) + " | "
                    + (row.status() == null ? "" : row.status().lastSeq()) + " | " + row.tapePosition() + " | "
                    + (row.matches() ? "yes" : "**NO**") + " |");
        }
        out.add("");
        out.add("## Metrics");
        out.add("");
        out.add("| Metric | Value |");
        out.add("|---|---|");
        r.metrics().forEach((k, v) -> out.add("| " + k + " | " + fmt(v) + " |"));
        return out;
    }

    private static String verdict(boolean pass, Header h) {
        return (pass ? "PASS" : "FAIL") + (h.screening() ? " (screening)" : "");
    }

    static String fmt(Double v) {
        if (v == null) return "";
        if (v == Math.rint(v) && Math.abs(v) < 1e12) return Long.toString(v.longValue());
        return String.format(Locale.ROOT, "%.3f", v);
    }
}
