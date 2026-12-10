package soak;

import org.junit.jupiter.api.Test;
import participant.BotSettings;
import participant.Bots;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoakValuesTest {

    @Test
    void onlyBotSettingLinesWithAValueAreTaken() {
        Map<String, String> m = SoakValues.parseExample(List.of(
                "# a comment",
                "BOTS_IPV4=172.30.0.10",
                "BOTS_JAVA_OPTS=-Xmx256m",
                "BOTS_MEM_LIMIT=512m",
                "BOTS_SEED=",
                "  BOTS_MAKER_LEVELS = 10  ",
                "DB_PASSWORD=secret",
                "BOTS_SYMBOL=ASML"));
        assertEquals(Map.of("BOTS_MAKER_LEVELS", "10", "BOTS_SYMBOL", "ASML"), m);
        assertEquals(List.of("BOTS_MAKER_LEVELS", "BOTS_SYMBOL"), List.copyOf(m.keySet()));
    }

    @Test
    void overridesTakeBotSettingsButNeverAFixedOrContainerKey() {
        assertEquals(Map.of("BOTS_MAKER_LEVELS", "12"), SoakValues.parseOverrides(List.of("BOTS_MAKER_LEVELS=12")));
        assertThrows(IllegalArgumentException.class, () -> SoakValues.parseOverrides(List.of("BOTS_SEED=4")));
        assertThrows(IllegalArgumentException.class, () -> SoakValues.parseOverrides(List.of("BOTS_IPV4=1.2.3.4")));
        assertThrows(IllegalArgumentException.class, () -> SoakValues.parseOverrides(List.of("DB_URL=x")));
        assertThrows(IllegalArgumentException.class, () -> SoakValues.parseOverrides(List.of("BOTS_MAKER_LEVELS")));
    }

    @Test
    void theHarnessFixesVenueOpenSeedDurationAndNoCsv() {
        Map<String, String> env = SoakValues.botEnv(Map.of("BOTS_TREND_QTY", "50", "BOTS_CSV", "x.csv"),
                Map.of("BOTS_TREND_QTY", "", "BOTS_MAKER_LEVELS", "12"), 18080, 7, 2_745);
        assertEquals("http://localhost:18080", env.get("BOTS_VENUE_URL"));
        assertEquals("1000.00", env.get("BOTS_OPEN_PX"));
        assertEquals("7", env.get("BOTS_SEED"));
        assertEquals("2745", env.get("BOTS_DURATION_SECONDS"));
        assertEquals("none", env.get("BOTS_CSV"));
        assertFalse(env.containsKey("BOTS_TREND_QTY"));   // a blank override unsets
        assertEquals("12", env.get("BOTS_MAKER_LEVELS"));
        assertEquals("BOTS_CSV=none", SoakValues.lines(env).get(0));
    }

    @Test
    void theRepoExampleResolvesToTheProductionValuesAndTheirMinimumOrders() throws Exception {
        Path example = Path.of("..", "..", "deploy", "credo.env.example");
        Map<String, String> env = SoakValues.botEnv(
                SoakValues.parseExample(Files.readAllLines(example, StandardCharsets.UTF_8)), Map.of(), 18080, 1, 2_745);
        BotSettings s = SoakValues.resolve(env);
        assertEquals(45, s.makerLevels());
        assertEquals(300, s.makerLevelMaxQty());
        assertEquals(10_000_000L, s.openPxUnits());
        Map<Bots.Owner, SoakValues.Limit> l = SoakValues.limits(s, s.openPxUnits());
        assertEquals(new SoakValues.Limit(Bots.Owner.MAKER, 17_000, 100), l.get(Bots.Owner.MAKER));
        assertEquals(new SoakValues.Limit(Bots.Owner.TREND, 1_500, 50), l.get(Bots.Owner.TREND));
        assertEquals(new SoakValues.Limit(Bots.Owner.REVERT, 2_000, 100), l.get(Bots.Owner.REVERT));
        assertEquals(new SoakValues.Limit(Bots.Owner.NOISE, 1_000, 10), l.get(Bots.Owner.NOISE));
        assertEquals(new SoakValues.Limit(Bots.Owner.INST, 6_000, 200), l.get(Bots.Owner.INST));
        assertFalse(l.get(Bots.Owner.MAKER).taker());
        assertTrue(l.get(Bots.Owner.INST).taker());
    }

    /** P22-6 (b): the maker and gate values of the repo example are the development defaults. */
    @Test
    void theMakerAndGateDevDefaultsEqualTheRepoExample() throws Exception {
        Path example = Path.of("..", "..", "deploy", "credo.env.example");
        BotSettings prod = SoakValues.resolve(SoakValues.botEnv(
                SoakValues.parseExample(Files.readAllLines(example, StandardCharsets.UTF_8)), Map.of(), 18080, 1, 60));
        BotSettings dev = SoakValues.resolve(SoakValues.botEnv(Map.of(), Map.of(), 18080, 1, 60));
        assertEquals(prod.maxOrderQty(), dev.maxOrderQty());
        assertEquals(prod.maxOpenOrders(), dev.maxOpenOrders());
        assertEquals(prod.bandPercent(), dev.bandPercent());
        assertEquals(prod.makerLevels(), dev.makerLevels());
        assertEquals(prod.makerLevelMaxQty(), dev.makerLevelMaxQty());
        assertEquals(prod.makerHalfSpreadTicks(), dev.makerHalfSpreadTicks());
        assertEquals(prod.makerRequoteMoveTicks(), dev.makerRequoteMoveTicks());
        assertEquals(prod.makerRequoteIntervalMillis(), dev.makerRequoteIntervalMillis());
        assertEquals(prod.makerMinRequoteGapMillis(), dev.makerMinRequoteGapMillis());
        assertEquals(prod.makerMaxPosition(), dev.makerMaxPosition());
        assertEquals(prod.makerSkewClip(), dev.makerSkewClip());
        assertEquals(prod.makerMaxSkewTicks(), dev.makerMaxSkewTicks());
        assertEquals(prod.makerAnchorMaxPullTicks(), dev.makerAnchorMaxPullTicks());
        assertEquals(prod.makerFairAnchorWeightPct(), dev.makerFairAnchorWeightPct());
        assertEquals(prod.makerSoftLimitPct(), dev.makerSoftLimitPct());
        assertEquals(prod.makerSizeSkewPct(), dev.makerSizeSkewPct());
        assertTrue(2 * prod.makerLevels() + 2 <= prod.maxOpenOrders(), "the open-order cap holds the ladder");
    }

    @Test
    void aBadValueFailsAsItWouldInTheBots() {
        Map<String, String> env = SoakValues.botEnv(Map.of("BOTS_MAKER_LEVELS", "99"), Map.of(), 18080, 1, 60);
        assertThrows(IllegalArgumentException.class, () -> SoakValues.resolve(env));
    }
}
