package soak;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoakSummaryTest {

    private static RunReport.Result run(int index, long seed, double drift, boolean t1, boolean valid) {
        Map<String, Double> m = new LinkedHashMap<>();
        m.put("drift.maxAbs.ticks", drift);
        RunReport.Header h = new RunReport.Header("baseline", false, index, seed, 45, List.of(), "", "");
        return new RunReport.Result(h, 0, 1, m, new Targets(t1, true, true, true, true), List.of(),
                valid ? List.of() : List.of("observer connection dropped during the run"), true, List.of(), List.of());
    }

    @Test
    void spreadIsMinMedianMax() {
        assertEquals(new SoakSummary.Spread(1, 2, 9), SoakSummary.Spread.of(List.of(9.0, 1.0, 2.0)));
        assertEquals(new SoakSummary.Spread(1, 1.5, 2), SoakSummary.Spread.of(List.of(2.0, 1.0)));
        assertTrue(Double.isNaN(SoakSummary.Spread.of(List.of()).median()));
        assertEquals(8.0, SoakSummary.Spread.of(List.of(9.0, 1.0)).width());
    }

    @Test
    void acrossSeedsTakesTheFirstValidRunOfEachSeedAndTheRepeatTakesTheRepeatedSeed() {
        List<RunReport.Result> runs = List.of(run(1, 1, 92, true, false), run(2, 1, 80, true, true),
                run(3, 1, 70, true, true), run(4, 2, 40, true, true), run(5, 3, 10, true, true));
        List<RunReport.Result> seeds = SoakSummary.firstPerSeed(runs);
        assertEquals(List.of(2, 4, 5), seeds.stream().map(r -> r.header().runIndex()).toList());
        List<RunReport.Result> repeat = SoakSummary.repeatedSeed(runs);
        assertEquals(List.of(2, 3), repeat.stream().map(r -> r.header().runIndex()).toList());
    }

    @Test
    void aTargetHoldsOnlyWhenEveryValidRunPassesIt() {
        assertTrue(SoakSummary.holds(List.of(run(1, 1, 0, true, true), run(2, 2, 0, false, false)), Targets::t1));
        assertFalse(SoakSummary.holds(List.of(run(1, 1, 0, true, true), run(2, 2, 0, false, true)), Targets::t1));
        assertFalse(SoakSummary.holds(List.of(run(1, 1, 0, true, false)), Targets::t1));
    }

    @Test
    void theSummaryShowsEachRunTheSpreadsAndInvalidRuns() {
        List<RunReport.Result> runs = List.of(run(1, 1, 92, true, true), run(2, 1, 80, true, true),
                run(3, 2, 40, false, true), run(4, 3, 10, true, false));
        List<String> md = SoakSummary.markdown("Soak baseline", false, runs);
        assertTrue(md.contains("| drift.maxAbs.ticks | 92 | 80 | 40 | 10 | 40 / 66 / 92 | 12 |"), String.join("\n", md));
        assertTrue(md.contains("| T1 within ±2% | PASS | PASS | FAIL | INVALID | DOES NOT HOLD |"));
        assertTrue(md.stream().anyMatch(l -> l.startsWith("- Run 4 (seed 3) is **INVALID**")));
        assertTrue(SoakSummary.markdown("Soak tune", true, runs).get(0).contains("screening, not a verdict"));
    }
}
