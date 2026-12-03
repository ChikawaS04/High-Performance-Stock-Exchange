package soak;

import participant.BotSettings;
import participant.Bots;
import participant.InstitutionalStrategy;
import participant.MarketMakerStrategy;
import participant.MeanReversionStrategy;
import participant.NoiseTraderStrategy;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The bot values of a soak run (P22-1): the {@code BOTS_*} lines of {@code deploy/credo.env.example}
 * (the production values, so the harness and production cannot drift apart), then any
 * {@code --set} overrides, then the keys the harness fixes for a local run. The result is resolved
 * through the real {@link BotSettings}, so a bad value fails here exactly as it would in the bots.
 *
 * <p>A blank line value means unset, as in Compose. The container-only keys ({@code BOTS_IPV4},
 * {@code BOTS_MEM_LIMIT}, {@code BOTS_JAVA_OPTS}) are not bot settings and are skipped. Pure.
 */
public final class SoakValues {

    public static final List<String> NOT_BOT_SETTINGS = List.of("BOTS_IPV4", "BOTS_MEM_LIMIT", "BOTS_JAVA_OPTS");
    /** Keys the harness sets itself; an override of one is refused. */
    public static final List<String> FIXED = List.of("BOTS_VENUE_URL", "BOTS_OPEN_PX", "BOTS_SEED",
            "BOTS_DURATION_SECONDS", "BOTS_CSV");
    public static final String OPEN_PX = "1000.00";

    private SoakValues() { }

    /** The {@code BOTS_*} keys with a value, in file order. */
    public static Map<String, String> parseExample(List<String> lines) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).strip();
            String value = line.substring(eq + 1).strip();
            if (!key.startsWith("BOTS_") || NOT_BOT_SETTINGS.contains(key) || value.isEmpty()) continue;
            out.put(key, value);
        }
        return out;
    }

    /** {@code KEY=VALUE} overrides; each key must be a {@code BOTS_*} bot setting the harness does not fix. */
    public static Map<String, String> parseOverrides(List<String> sets) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String s : sets) {
            int eq = s.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("--set needs KEY=VALUE, got '" + s + "'");
            }
            String key = s.substring(0, eq).strip();
            if (!key.startsWith("BOTS_") || NOT_BOT_SETTINGS.contains(key)) {
                throw new IllegalArgumentException("--set takes a BOTS_* bot setting, got '" + key + "'");
            }
            if (FIXED.contains(key)) {
                throw new IllegalArgumentException(key + " is fixed by the harness and cannot be overridden");
            }
            out.put(key, s.substring(eq + 1).strip());
        }
        return out;
    }

    /** The full environment the bots process gets, sorted by key. */
    public static Map<String, String> botEnv(Map<String, String> example, Map<String, String> overrides,
                                             int port, long seed, long durationSeconds) {
        Map<String, String> env = new TreeMap<>(example);
        for (Map.Entry<String, String> e : overrides.entrySet()) {
            if (e.getValue().isEmpty()) env.remove(e.getKey()); else env.put(e.getKey(), e.getValue());
        }
        env.put("BOTS_VENUE_URL", "http://localhost:" + port);
        env.put("BOTS_OPEN_PX", OPEN_PX);
        env.put("BOTS_SEED", Long.toString(seed));
        env.put("BOTS_DURATION_SECONDS", Long.toString(durationSeconds));
        env.put("BOTS_CSV", "none");
        return env;
    }

    /** Resolve as the bots will; throws IllegalArgumentException naming a bad value. */
    public static BotSettings resolve(Map<String, String> env) {
        return BotSettings.from(new String[0], env, () -> {
            throw new IllegalStateException("BOTS_SEED is always set by the harness");
        });
    }

    /** One bot's position limit and smallest order on the side that adds inventory. */
    public record Limit(Bots.Owner owner, long limit, long minOrder) {
        public boolean taker() {
            return owner != Bots.Owner.MAKER;
        }
    }

    /**
     * Each enabled bot's limit and minimum order (review decision 1), from the resolved settings
     * and the strategy defaults {@code ParticipantSimMain} builds the bots with:
     * <ul>
     *   <li>maker: its innermost ladder level (100; the ladder's shape is the same at any depth);</li>
     *   <li>trend: {@code BOTS_TREND_QTY};</li>
     *   <li>revert: its size per step of distance (100), its smallest fade;</li>
     *   <li>noise: its minimum order (10);</li>
     *   <li>inst: its display clip (200) or its minimum parent if smaller. The clip, not the parent:
     *       with the iceberg refused by its own check, catch-up clips can still add.</li>
     * </ul>
     */
    public static Map<Bots.Owner, Limit> limits(BotSettings s, long openUnits) {
        Map<Bots.Owner, Limit> out = new EnumMap<>(Bots.Owner.class);
        if (s.enabled().contains("maker")) {
            long min = MarketMakerStrategy.Config.defaults(openUnits).levelQtys()[0];
            out.put(Bots.Owner.MAKER, new Limit(Bots.Owner.MAKER, s.makerMaxPositionResolved(), min));
        }
        if (s.enabled().contains("trend")) {
            out.put(Bots.Owner.TREND, new Limit(Bots.Owner.TREND, s.trendMaxPosition(), s.trendQty()));
        }
        if (s.enabled().contains("revert")) {
            long min = MeanReversionStrategy.Config.defaults(openUnits).qtyPerStep();
            out.put(Bots.Owner.REVERT, new Limit(Bots.Owner.REVERT, s.revertMaxPosition(), min));
        }
        if (s.enabled().contains("noise")) {
            long min = NoiseTraderStrategy.Config.defaults(openUnits).minQty();
            out.put(Bots.Owner.NOISE, new Limit(Bots.Owner.NOISE, s.noiseMaxPosition(), min));
        }
        if (s.enabled().contains("inst")) {
            long min = Math.min(InstitutionalStrategy.Config.defaults(openUnits).maxFloor(), s.instMinParent());
            out.put(Bots.Owner.INST, new Limit(Bots.Owner.INST, s.instMaxPosition(), min));
        }
        return out;
    }

    /** The values as {@code KEY=VALUE} lines, for the top of every report (A4). */
    public static List<String> lines(Map<String, String> env) {
        List<String> out = new ArrayList<>();
        new TreeMap<>(env).forEach((k, v) -> out.add(k + "=" + v));
        return out;
    }
}
