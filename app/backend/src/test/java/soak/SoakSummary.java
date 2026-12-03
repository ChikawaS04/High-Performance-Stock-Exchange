package soak;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The summary of a soak batch (P22-1): every metric per run, its spread across seeds (the first
 * valid run of each seed), and its run-to-run spread at a repeated seed (A5), which is the noise
 * floor every later comparison has to clear. INVALID runs are shown but left out of both spreads
 * and of the target verdicts.
 */
public final class SoakSummary {

    private SoakSummary() { }

    /** Min, median and max of some values; NaN everywhere when there are none. */
    public record Spread(double min, double median, double max) {
        public static Spread of(List<Double> values) {
            if (values.isEmpty()) {
                return new Spread(Double.NaN, Double.NaN, Double.NaN);
            }
            double[] v = values.stream().mapToDouble(Double::doubleValue).toArray();
            Arrays.sort(v);
            int n = v.length;
            double med = n % 2 == 1 ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2;
            return new Spread(v[0], med, v[n - 1]);
        }

        public double width() {
            return max - min;
        }
    }

    /** The first valid run of each seed, in run order. */
    public static List<RunReport.Result> firstPerSeed(List<RunReport.Result> runs) {
        Set<Long> seen = new LinkedHashSet<>();
        List<RunReport.Result> out = new ArrayList<>();
        for (RunReport.Result r : runs) {
            if (r.valid() && seen.add(r.header().seed())) out.add(r);
        }
        return out;
    }

    /** The valid runs of the first seed that was run more than once; empty when none was. */
    public static List<RunReport.Result> repeatedSeed(List<RunReport.Result> runs) {
        Map<Long, List<RunReport.Result>> bySeed = new LinkedHashMap<>();
        for (RunReport.Result r : runs) {
            if (r.valid()) bySeed.computeIfAbsent(r.header().seed(), k -> new ArrayList<>()).add(r);
        }
        return bySeed.values().stream().filter(l -> l.size() > 1).findFirst().orElse(List.of());
    }

    private static List<Double> values(List<RunReport.Result> runs, String key) {
        List<Double> out = new ArrayList<>();
        for (RunReport.Result r : runs) {
            Double v = r.metrics().get(key);
            if (v != null && !v.isNaN()) out.add(v);
        }
        return out;
    }

    /** A target holds for the batch when every valid run passes it; false with no valid run. */
    public static boolean holds(List<RunReport.Result> runs, java.util.function.Predicate<Targets> t) {
        List<RunReport.Result> valid = runs.stream().filter(RunReport.Result::valid).toList();
        return !valid.isEmpty() && valid.stream().allMatch(r -> t.test(r.targets()));
    }

    public static List<String> markdown(String title, boolean screening, List<RunReport.Result> runs) {
        List<String> out = new ArrayList<>();
        List<RunReport.Result> seeds = firstPerSeed(runs);
        List<RunReport.Result> repeat = repeatedSeed(runs);
        out.add("# " + title + (screening ? " (screening, not a verdict)" : ""));
        out.add("");
        out.add(runs.size() + " run(s); " + seeds.size() + " distinct seed(s) with a valid run"
                + (repeat.isEmpty() ? "" : "; seed " + repeat.get(0).header().seed() + " run " + repeat.size()
                + " times") + ". Few seeds are weak evidence: read a difference only where it is wider than "
                + "the run-to-run spread at the repeated seed.");
        out.add("");
        for (RunReport.Result r : runs) {
            if (!r.valid()) out.add("- Run " + r.header().runIndex() + " (seed " + r.header().seed() + ") is **INVALID**: "
                    + String.join("; ", r.invalidReasons()));
        }
        out.add("");
        out.add("## Targets");
        out.add("");
        StringBuilder head = new StringBuilder("| Target |");
        StringBuilder rule = new StringBuilder("|---|");
        for (RunReport.Result r : runs) {
            head.append(" run ").append(r.header().runIndex()).append(" seed ").append(r.header().seed()).append(" |");
            rule.append("---|");
        }
        head.append(" All valid runs |");
        rule.append("---|");
        out.add(head.toString());
        out.add(rule.toString());
        target(out, "T1 within ±2%", runs, Targets::t1, screening);
        target(out, "T2 no side empty > 2 s", runs, Targets::t2, screening);
        target(out, "T3 maker never at hard limit", runs, Targets::t3, screening);
        target(out, "T4 no taker pinned > 10%", runs, Targets::t4, screening);
        target(out, "T5 median levels each side", runs, Targets::t5, screening);
        out.add("");
        out.add("## Metrics");
        out.add("");
        StringBuilder mh = new StringBuilder("| Metric |");
        StringBuilder mr = new StringBuilder("|---|");
        for (RunReport.Result r : runs) {
            mh.append(" run ").append(r.header().runIndex()).append(" s").append(r.header().seed())
                    .append(r.valid() ? "" : " INVALID").append(" |");
            mr.append("---|");
        }
        mh.append(" Across seeds min / median / max | Repeated-seed spread |");
        mr.append("---|---|");
        out.add(mh.toString());
        out.add(mr.toString());
        for (String key : metricKeys(runs)) {
            StringBuilder row = new StringBuilder("| ").append(key).append(" |");
            for (RunReport.Result r : runs) row.append(' ').append(RunReport.fmt(r.metrics().get(key))).append(" |");
            Spread s = Spread.of(values(seeds, key));
            Spread rep = Spread.of(values(repeat, key));
            row.append(' ').append(Double.isNaN(s.min()) ? "" : RunReport.fmt(s.min()) + " / " + RunReport.fmt(s.median())
                    + " / " + RunReport.fmt(s.max())).append(" |");
            row.append(' ').append(Double.isNaN(rep.min()) ? "" : RunReport.fmt(rep.width())).append(" |");
            out.add(row.toString());
        }
        return out;
    }

    private static void target(List<String> out, String name, List<RunReport.Result> runs,
                               java.util.function.Predicate<Targets> t, boolean screening) {
        StringBuilder row = new StringBuilder("| ").append(name).append(" |");
        for (RunReport.Result r : runs) {
            row.append(' ').append(r.valid() ? (t.test(r.targets()) ? "PASS" : "FAIL") : "INVALID").append(" |");
        }
        row.append(' ').append(holds(runs, t) ? "HOLDS" : "DOES NOT HOLD").append(screening ? " (screening)" : "")
                .append(" |");
        out.add(row.toString());
    }

    private static List<String> metricKeys(List<RunReport.Result> runs) {
        Set<String> keys = new LinkedHashSet<>();
        for (RunReport.Result r : runs) keys.addAll(r.metrics().keySet());
        return new ArrayList<>(keys);
    }

    public static void write(Path dir, String title, boolean screening, List<RunReport.Result> runs) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve("summary.md"), markdown(title, screening, runs), StandardCharsets.UTF_8);
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("title", title);
        json.put("screening", screening);
        List<Map<String, Object>> rs = new ArrayList<>();
        for (RunReport.Result r : runs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("run", r.header().runIndex());
            m.put("seed", r.header().seed());
            m.put("valid", r.valid());
            m.put("invalidReasons", r.invalidReasons());
            m.put("targets", List.of(r.targets().t1(), r.targets().t2(), r.targets().t3(), r.targets().t4(),
                    r.targets().t5()));
            m.put("metrics", r.metrics());
            rs.add(m);
        }
        json.put("runs", rs);
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(dir.resolve("summary.json").toFile(), json);
    }
}
