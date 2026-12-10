package soak;

import participant.BotSettings;
import participant.Bots;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

/**
 * The P22-1 soak harness: for each seed, a local venue on port 18080 (scratch data and Aeron
 * folders, no database, no Alpaca key) and the five bots, each its own child process running
 * exactly what production runs ({@code Main} and {@code participant.ParticipantSimMain}), watched
 * by a read-only {@link SoakObserver}. One report per run and one summary per batch.
 *
 * <pre>
 *   soak.SoakRunner [--seeds 1,1,2,3] [--minutes 45] [--label baseline] [--screening]
 *                   [--set BOTS_KEY=VALUE]... [--values ../../deploy/credo.env.example] [--out DIR]
 * </pre>
 *
 * A run under 45 minutes, or one given {@code --screening}, is labelled screening and its verdicts
 * are not verdicts (A8). Runs go one after another. Every child and its descendants are destroyed
 * in a finally block and by a shutdown hook (A6), and each report records whether 18080 was free at
 * the end. Started by {@code scripts/soak.sh}; not part of the image and not a unit test.
 */
public final class SoakRunner {

    public static final int PORT = 18080;
    public static final int VERDICT_MINUTES = 45;
    /** Bots run this long past the window, so the window ends before they cancel and stop. */
    static final long BOT_EXTRA_SECONDS = 45;
    /** The market must be two-sided within this long of the bots starting. */
    static final long FORM_BOUND_SECONDS = 40;

    private static final List<Process> CHILDREN = new CopyOnWriteArrayList<>();

    private SoakRunner() { }

    record Args(List<Long> seeds, int minutes, String label, boolean screening, List<String> sets, Path values, Path out) { }

    public static void main(String[] argv) throws Exception {
        Args a;
        try {
            a = parse(argv);
        } catch (IllegalArgumentException e) {
            System.err.println("soak: " + e.getMessage());
            System.exit(2);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(SoakRunner::destroyChildren, "soak-cleanup"));

        Map<String, String> example = SoakValues.parseExample(Files.readAllLines(a.values(), StandardCharsets.UTF_8));
        Map<String, String> overrides = SoakValues.parseOverrides(a.sets());
        // Resolve once up front, so a bad value stops the batch before anything starts.
        SoakValues.resolve(SoakValues.botEnv(example, overrides, PORT, a.seeds().get(0), a.minutes() * 60L + BOT_EXTRA_SECONDS));

        if (!portFree()) {
            System.err.println("soak: port " + PORT + " is in use; stop whatever holds it first");
            System.exit(2);
            return;
        }
        Files.createDirectories(a.out());
        log("batch " + a.out().toAbsolutePath() + ": seeds " + a.seeds() + ", " + a.minutes() + " min, label "
                + a.label() + (a.screening() ? " (screening)" : ""));

        List<RunReport.Result> results = new ArrayList<>();
        for (int i = 0; i < a.seeds().size(); i++) {
            long seed = a.seeds().get(i);
            Path dir = a.out().resolve(String.format(Locale.ROOT, "run-%d-seed-%d", i + 1, seed));
            RunReport.Result r = runOne(a, i + 1, seed, example, overrides, dir);
            RunReport.write(dir, r);
            results.add(r);
            SoakSummary.write(a.out(), "Soak " + a.label(), a.screening(), results);
            log("run " + (i + 1) + " done: " + (r.valid() ? "VALID" : "INVALID " + r.invalidReasons()) + ", targets "
                    + r.targets());
            if (!r.portFreeAtEnd()) {
                log("port " + PORT + " still in use after run " + (i + 1) + "; stopping the batch");
                break;
            }
        }
        log("summary " + a.out().resolve("summary.md").toAbsolutePath());
    }

    static Args parse(String[] argv) {
        List<Long> seeds = List.of(1L, 1L, 2L, 3L);
        int minutes = VERDICT_MINUTES;
        String label = "baseline";
        boolean screening = false;
        List<String> sets = new ArrayList<>();
        Path values = Path.of("..", "..", "deploy", "credo.env.example");
        Path out = null;
        for (int i = 0; i < argv.length; i++) {
            String f = argv[i];
            switch (f) {
                case "--screening" -> screening = true;
                case "--seeds", "--minutes", "--label", "--set", "--values", "--out" -> {
                    if (i + 1 >= argv.length) throw new IllegalArgumentException(f + " needs a value");
                    String v = argv[++i];
                    switch (f) {
                        case "--seeds" -> {
                            List<Long> s = new ArrayList<>();
                            for (String p : v.split(",")) s.add(Long.parseLong(p.strip()));
                            if (s.isEmpty()) throw new IllegalArgumentException("--seeds names no seed");
                            seeds = s;
                        }
                        case "--minutes" -> {
                            minutes = Integer.parseInt(v);
                            if (minutes < 1 || minutes > 240) throw new IllegalArgumentException("--minutes must be 1 to 240");
                        }
                        case "--label" -> {
                            if (!v.matches("[A-Za-z0-9._-]+")) throw new IllegalArgumentException("--label: letters, digits, . _ - only");
                            label = v;
                        }
                        case "--set" -> sets.add(v);
                        case "--values" -> values = Path.of(v);
                        default -> out = Path.of(v);
                    }
                }
                default -> throw new IllegalArgumentException("unknown argument " + f);
            }
        }
        if (minutes < VERDICT_MINUTES) screening = true;
        if (out == null) {
            out = Path.of("soak-output", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                    + "-" + label + (screening ? "-screening" : ""));
        }
        return new Args(seeds, minutes, label, screening, sets, values, out);
    }

    private static RunReport.Result runOne(Args a, int index, long seed, Map<String, String> example,
                                           Map<String, String> overrides, Path dir) throws Exception {
        Files.createDirectories(dir);
        Path scratch = dir.resolve("scratch");
        Map<String, String> botEnv = SoakValues.botEnv(example, overrides, PORT, seed, a.minutes() * 60L + BOT_EXTRA_SECONDS);
        BotSettings settings = SoakValues.resolve(botEnv);
        long open = settings.openPxUnits();
        Map<Bots.Owner, SoakValues.Limit> limits = SoakValues.limits(settings, open);
        List<String> problems = new ArrayList<>();
        SoakObserver obs = new SoakObserver(open);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        long windowStart = 0;
        long windowEnd = 0;
        Process venue = null;
        Process bots = null;
        try {
            log("run " + index + " seed " + seed + ": starting the venue on " + PORT);
            venue = start(dir, "venue", venueEnv(scratch), List.of("-Xmx1g", "Main"));
            if (!awaitHealth(http, Duration.ofSeconds(90))) {
                problems.add("the venue did not answer /health within 90 s");
                return finish(a, index, seed, dir, obs, 0, 0, limits, settings, botEnv, problems, http);
            }
            obs.connect(http, URI.create("ws://localhost:" + PORT + "/ws"));
            long botsStart = System.currentTimeMillis() * 1_000_000L;
            bots = start(dir, "bots", botsProcessEnv(botEnv), List.of("-Xms128m", "-Xmx256m", "participant.ParticipantSimMain"));
            long formed = awaitFormed(obs, Duration.ofSeconds(FORM_BOUND_SECONDS));
            if (formed < 0) {
                problems.add("no two-sided book within " + FORM_BOUND_SECONDS + " s of the bots starting");
            } else if (formed - botsStart > FORM_BOUND_SECONDS * RunReport.SECOND) {
                problems.add("the book formed " + (formed - botsStart) / RunReport.SECOND + " s after the bots started");
            }
            windowStart = formed < 0 ? botsStart : formed;
            windowEnd = windowStart + a.minutes() * RunReport.MINUTE;
            log("run " + index + ": window opens, " + a.minutes() + " minutes");
            long bound = a.minutes() * 60L + BOT_EXTRA_SECONDS + 90;
            if (!bots.waitFor(bound, TimeUnit.SECONDS)) {
                problems.add("the bots did not exit within " + bound + " s");
            } else if (bots.exitValue() != 0) {
                problems.add("the bots exited with code " + bots.exitValue());
            }
            return finish(a, index, seed, dir, obs, windowStart, windowEnd, limits, settings, botEnv, problems, http);
        } finally {
            obs.close();
            stop(bots);
            stop(venue);
            deleteTree(scratch);
        }
    }

    private static RunReport.Result finish(Args a, int index, long seed, Path dir, SoakObserver obs, long start, long end,
                                           Map<Bots.Owner, SoakValues.Limit> limits, BotSettings settings,
                                           Map<String, String> botEnv, List<String> problems, HttpClient http)
            throws IOException {
        obs.close();
        destroyChildren();
        boolean free = awaitPortFree(Duration.ofSeconds(20));
        // slf4j-simple writes to stderr; read both streams of each child.
        List<String> botLog = new ArrayList<>(readLines(dir.resolve("bots.out.log")));
        botLog.addAll(readLines(dir.resolve("bots.err.log")));
        List<String> venueLog = new ArrayList<>(readLines(dir.resolve("venue.out.log")));
        venueLog.addAll(readLines(dir.resolve("venue.err.log")));
        String venueConfig = venueLog.stream()
                .filter(l -> l.contains("Starting with ExchangeConfig")).findFirst()
                .map(l -> l.substring(l.indexOf("ExchangeConfig"))).orElse("(not found in the venue log)");
        RunReport.Header header = new RunReport.Header(a.label(), a.screening(), index, seed, a.minutes(),
                SoakValues.lines(botEnv), settings.toString(), venueConfig);
        return RunReport.compute(header, obs, start, end, limits, settings.makerLevels(),
                StatusCheck.lastStatus(botLog), StatusCheck.activity(botLog), problems, free);
    }

    // --- processes -------------------------------------------------------------------------

    private static Process start(Path dir, String name, Map<String, String> env, List<String> tail) throws IOException {
        String java = ProcessHandle.current().info().command().orElse("java");
        List<String> cmd = new ArrayList<>();
        cmd.add(java);
        cmd.add("--add-exports");
        cmd.add("java.base/jdk.internal.misc=ALL-UNNAMED");
        cmd.addAll(tail.subList(0, tail.size() - 1));
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(tail.get(tail.size() - 1));
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .redirectOutput(dir.resolve(name + ".out.log").toFile())
                .redirectError(dir.resolve(name + ".err.log").toFile());
        pb.environment().clear();
        pb.environment().putAll(env);
        Process p = pb.start();
        CHILDREN.add(p);
        return p;
    }

    /** The machine's environment minus the database, Alpaca and bot variables. */
    private static Map<String, String> baseEnv() {
        Map<String, String> env = new java.util.HashMap<>(System.getenv());
        env.keySet().removeIf(k -> k.startsWith("DB_") || k.startsWith("ALPACA_") || k.startsWith("BOTS_"));
        return env;
    }

    private static Map<String, String> venueEnv(Path scratch) throws IOException {
        Files.createDirectories(scratch.resolve("data"));
        Files.createDirectories(scratch.resolve("aeron"));
        Map<String, String> env = baseEnv();
        env.put("EXCHANGE_PORT", Integer.toString(PORT));
        env.put("EXCHANGE_DATA_DIR", scratch.resolve("data").toAbsolutePath().toString());
        env.put("AERON_DIR", scratch.resolve("aeron").toAbsolutePath().toString());
        return env;
    }

    private static Map<String, String> botsProcessEnv(Map<String, String> botEnv) {
        Map<String, String> env = baseEnv();
        env.putAll(botEnv);
        return env;
    }

    /** Destroys a child and every descendant; forcibly after 15 s. */
    private static void stop(Process p) {
        if (p == null) return;
        List<ProcessHandle> all = new ArrayList<>(p.descendants().toList());
        all.forEach(ProcessHandle::destroy);
        p.destroy();
        try {
            if (!p.waitFor(15, TimeUnit.SECONDS)) p.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        all.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        CHILDREN.remove(p);
    }

    /** The shutdown hook and the finish path: every child left, with its descendants. */
    static void destroyChildren() {
        for (Process p : CHILDREN) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
        for (Process p : CHILDREN) {
            try {
                p.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        CHILDREN.clear();
    }

    // --- waits (bounded polls of external processes) -------------------------------------

    private static boolean awaitHealth(HttpClient http, Duration bound) {
        long deadline = System.nanoTime() + bound.toNanos();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + PORT + "/health"))
                .timeout(Duration.ofSeconds(3)).GET().build();
        while (System.nanoTime() < deadline) {
            try {
                if (http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) return true;
            } catch (IOException e) {
                // not up yet
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            pause();
        }
        return false;
    }

    private static long awaitFormed(SoakObserver obs, Duration bound) {
        long deadline = System.nanoTime() + bound.toNanos();
        while (System.nanoTime() < deadline) {
            long f = obs.formedNanos();
            if (f >= 0) return f;
            pause();
        }
        return obs.formedNanos();
    }

    private static boolean awaitPortFree(Duration bound) {
        long deadline = System.nanoTime() + bound.toNanos();
        while (System.nanoTime() < deadline) {
            if (portFree()) return true;
            pause();
        }
        return portFree();
    }

    /** Nothing accepts on 18080 and it can be bound. */
    static boolean portFree() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("localhost", PORT), 500);
            return false;
        } catch (IOException e) {
            // nothing listening; now make sure it can be bound
        }
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(false);
            ss.bind(new InetSocketAddress(PORT));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void pause() {
        LockSupport.parkNanos(250_000_000L);
    }

    // --- files ------------------------------------------------------------------------------

    private static List<String> readLines(Path p) throws IOException {
        return Files.exists(p) ? Files.readAllLines(p, StandardCharsets.UTF_8) : List.of();
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) return;
        try (Stream<Path> s = Files.walk(root)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    // a file still mapped by a dying process; the folder is under soak-output, which git ignores
                }
            });
        } catch (IOException e) {
            // leave it
        }
    }

    private static void log(String s) {
        System.out.println("[soak " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "] " + s);
    }
}
