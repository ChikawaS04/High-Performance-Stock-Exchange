import clearing.Clearing;
import clearing.DatabaseRetention;
import clearing.DemoReset;
import config.ExchangeConfig;
import config.SpinBudget;
import db.DatabaseReferenceSource;
import engine.MatchingEngine;
import gateway.OrderGateway;
import http.ApiService;
import http.AuthRoutes;
import http.ManagementRoutes;
import journal.JournaledPipeline;
import market.IgnitionService;
import market.MarketDataService;
import net.AccessControl;
import net.ResendService;
import net.WebSocketServer;
import publisher.ExecutionFrames;
import publisher.TradeLogger;
import publisher.WebSocketPublisher;
import reporter.Reporter;
import risk.RiskDesk;
import risk.RiskLoader;
import risk.RiskStage;
import risk.StageSync;
import session.ConfigReferenceSource;
import session.ReferenceSource;
import session.SessionController;
import session.SessionScheduler;
import session.VenueStartup;
import util.DiskGuard;
import util.EpochNanoClock;
import util.FailStop;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Assembles the venue and runs it until a termination signal.
 *
 * <p>Note: no package declaration. Main sits at the root of {@code src/main/java} per the
 * SRS §7 project structure.
 *
 * <p>The wired path, end to end (P15-4, SRS §1.2):
 * <pre>
 *   React client --ws--> WebSocketFrameHandler --JSON--> JsonToFix --FIX bytes-->
 *   OrderGateway --> [inbound ring] --> Sequencer --> recorded inbound stream (Aeron IPC + Archive)
 *        --> EngineAgent (gated on the recorded position) --> MatchingEngineHandler --> MatchingEngine
 *                                              |
 *                                              +--> [outbound ring]  --> OutboundRecorder --> recorded outbound stream
 *                                              |                     --> WebSocketPublisher (EXEC)
 *                                              |                     --> TradeLogger
 *                                              +--> [snapshot ring]  --> WebSocketPublisher (BOOK)
 *                                                                    --> MarketDataService
 * </pre>
 * No command is matched before the Archive has recorded it (SRS §5.7). Every execution event is
 * recorded on the outbound stream (P15-6), which RESEND replays to the requesting client only.
 *
 * <p><b>Configuration.</b> Every setting comes from environment variables with development
 * defaults ({@link ExchangeConfig}, D9). The JVM needs
 * {@code --add-exports java.base/jdk.internal.misc=ALL-UNNAMED} for Agrona; from
 * {@code app/backend} run {@code mvn -q compile exec:exec@exchange}, or the shared IntelliJ run
 * configuration "Exchange Main".
 *
 * <p><b>Single-writer discipline (§5.2).</b> Each ring and stream has one producer: the gateway
 * on the risk stage's command ring (called only from the single Netty worker), the risk stage on
 * inbound (P24-5), the sequencer on the recorded inbound stream, and {@code MatchingEngineHandler}
 * on both outbound rings (on the engine agent's thread), which also produces the L3 ring (P23-2)
 * consumed by the L3 book builder on its own thread.
 * This class never touches the book: every order enters through the gateway.
 *
 * <p><b>Startup order</b> ({@link JournaledPipeline} documents its part): journal, outbound
 * recording (its last seq is the replay publish floor), newest valid snapshot, inbound
 * publication and sequencer, engine subscription, rings, recorder and agent; then the gateway,
 * resend service, server and publisher, with subscribers registered; then consumers start, the
 * engine thread replays the journal tail (publishing and recording only the events the outbound
 * recording lacks) and the recovered book; then the server's event loops are created, the session
 * controller issues the session commands on the worker event loop (the gateway's only thread, D15)
 * and waits until the engine has applied them, and only then is the port bound
 * ({@link VenueStartup}, P15-8). So the engine is subscribed before the first command is offered,
 * and no client order can arrive before the session is open. A restart within 10 s of a crash
 * waits and retries the journal once. A snapshot that disagrees with the journal, data from
 * before the session lifecycle, or a session the controller cannot open refuses startup (exit 2)
 * with a message saying what to do.
 *
 * <p><b>Database (P15-9).</b> With {@code DB_URL} set, the schema step and session reference data
 * come from PostgreSQL, on this thread and then the session scheduler's, never on the critical path
 * (SRS 5.9): a database that cannot be reached delays opening a day, never an open one, and there is
 * no fallback to configuration. A database that answers with something wrong refuses startup.
 * Also with {@code DB_URL} set, the {@link Reporter} moves the journal into the database on its own
 * thread from the moment the port is bound (P15-10); it reads only the recordings, so it cannot delay
 * matching. End-of-day clearing (P15-11) runs on its own thread too, woken when the Reporter records
 * a closed day, and nets and rolls that day forward once every execution up to the close is applied.
 * The read-only {@code /api} reports (P15-12) run on their own executor with their own connections,
 * never on an event loop; without {@code DB_URL} the server answers all of {@code /api} with 404.
 * The {@code /auth} routes (P24-2) run the same way on their own executor with read-write connections;
 * without {@code DB_URL} they are a 404 too.
 *
 * <p><b>Ignition price (P16-3).</b> With {@code ALPACA_KEY_ID} and {@code ALPACA_SECRET_KEY} set,
 * {@code GET /market/ignition} serves the session symbol's market open, fetched from Alpaca on its own
 * thread and cached; without them the route is a 404.
 *
 * <p><b>Disk and retention (P16-8).</b> The disk guard watches the data directory's filesystem and refuses NEW
 * orders at the gateway below {@code DISK_STOP_FREE_BYTES}; with {@code DB_URL} set, database retention deletes
 * the detail rows of COMPLETE dates outside {@code DB_RETENTION_DAYS} on its own thread.
 *
 * <p><b>Shutdown.</b> On a termination signal: stop the session scheduler, stop the server (no more input), stop database retention, stop clearing, stop the Reporter, then drain the
 * pipeline by progress, write a snapshot of the final state and close the journal, so the next
 * start replays nothing. Shutdown does not close the session: a restart is not the end of the
 * trading day, and the next start resumes it. A fatal error in the sequencer or engine halts the JVM with
 * {@link FailStop#EXIT_CODE} instead, skipping this hook; the next start recovers from the
 * newest snapshot and the journal.
 *
 * <p><b>Time (P7-1, extended P7-2).</b> One {@link EpochNanoClock} is constructed here and shared
 * by the gateway (receipt stamp, which the journal keeps, D1) and the WebSocket edge (raw-FIX echo
 * stamp), so both live in one epoch-nanos domain. The engine reads no clock (P15-2).
 */
public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    /** Exit status when the configuration, the journal or recovery refuses startup. */
    private static final int STARTUP_FAILED = 2;

    private static final long SCHEDULER_STOP_TIMEOUT_MS = 5_000L;

    private Main() {
        // Entry point only.
    }

    public static void main(String[] args) throws Exception {
        // --- 1. Configuration --------------------------------------------------------------
        final ExchangeConfig config;
        final ReferenceSource source;
        final JournaledPipeline pipeline;
        try {
            config = ExchangeConfig.fromEnvironment();
            log.info("Starting with {}", config);
            for (String warning : SpinBudget.warnings(config, Runtime.getRuntime().availableProcessors())) {
                log.warn(warning);
            }

            // Nothing else can say who may trade, and nothing may trade unchecked once sign-in is required (P24-3).
            if (config.authSettings().enforced() && config.dbUrl() == null) {
                throw new IllegalStateException("AUTH_ENFORCED is true but " + ExchangeConfig.DB_URL
                        + " is not set: sessions and API keys are checked in the database");
            }

            // Before the journal: a database that answers with something wrong refuses startup here.
            if (config.dbUrl() == null) {
                log.info("Session reference data from configuration: {} is not set", ExchangeConfig.DB_URL);
                source = new ConfigReferenceSource(config);
            } else {
                log.info("Session reference data and the trading calendar from the database");
                source = DatabaseReferenceSource.open(config);
            }

            // --- 2. Journal, recordings, snapshot, sequencer, engine subscription, rings, agent --
            pipeline = new JournaledPipeline(config, new MatchingEngine(), FailStop.HALT);
        } catch (RuntimeException e) {
            log.error("Startup refused: {}", e.getMessage(), e);
            System.exit(STARTUP_FAILED);
            return;
        }

        // --- 3. Gateway and network edge ---------------------------------------------------
        // One epoch-nanos clock, shared by the gateway and the WebSocket edge (P7-1).
        EpochNanoClock clock = new EpochNanoClock();
        // The disk guard (P16-8): its first sample is taken here, before the port binds, so its hard stop
        // (NEW refused at the gateway, before sequencing) holds from the first frame.
        AtomicReference<DatabaseRetention> dbRetentionRef = new AtomicReference<>();
        final DiskGuard disk;
        try {
            disk = DiskGuard.forDataDir(config.dataDir(), config.diskWarnFreeBytes(), config.diskStopFreeBytes(),
                    config.diskStopHysteresisBytes(), () -> {
                        DatabaseRetention db = dbRetentionRef.get();
                        return DiskGuard.retentionHeld(pipeline.journalRetention(), db == null ? null : db.status());
                    }, clock);
        } catch (IOException | RuntimeException e) {
            log.error("Startup refused: cannot read the filesystem of {}: {}", config.dataDir(), e.toString(), e);
            pipeline.shutdown();
            System.exit(STARTUP_FAILED);
            return;
        }
        pipeline.attachDisk(disk::status);
        log.info("Disk guard: {} bytes free on the filesystem of {} (warn below {}, NEW refused below {})",
                disk.status().freeBytes(), config.dataDir(), config.diskWarnFreeBytes(), config.diskStopFreeBytes());
        // With the Alpaca keys set, /market/ignition serves the market open (P16-3). Started now, so the
        // first terminal usually finds it cached; the server owns it and closes it when it stops.
        IgnitionService ignition = IgnitionService.forVenue(config);
        if (ignition != null) {
            ignition.start();
        }
        // The risk stage (P24-5, D12): every command passes it, and it alone feeds the inbound ring. It checks
        // external participants only, so with sign-in not enforced it passes everything on.
        RiskStage risk = pipeline.attachRiskStage(ignition == null ? () -> -1L : ignition::openPx);
        risk.stampCancelsWith(clock);
        // The demo's nightly reset (P24-7a-2), only while sign-in is enforced: until then nothing of it is touched.
        if (config.demoReset() != null) risk.resetDemo(DemoReset.PARTICIPANT_ID);
        StageSync riskSync = StageSync.forVenue(config, risk);
        OrderGateway gateway = new OrderGateway(risk, clock, disk);
        disk.countRefusalsFrom(gateway::refusedNewOrders);
        disk.start();
        // RESEND: replays the outbound recording with the live EXEC serializer; the server owns it.
        // Public clients get their own small pool, an interval and a depth floor (P16-9).
        ResendService resend = new ResendService(pipeline.outboundHistory(), new ExecutionFrames(),
                new ResendService.Limits(config.resendPublicMaxPending(),
                        config.resendPublicIntervalMillis() * 1_000_000L, config.resendPublicMaxEvents()));
        // Public access limits on the WebSocket port (P16-9, D15): frame buckets, the 1008 close, connection caps.
        AccessControl access = new AccessControl(new AccessControl.Limits(
                config.wsChannelRate(), config.wsChannelBurst(), config.wsClientRate(), config.wsClientBurst(),
                config.wsPublicRate(), config.wsPublicBurst(), config.wsOverLimitCloseMillis(),
                config.wsMaxConnections(), config.wsMaxConnectionsPerClient(), config.wsIdleClientsMax(),
                config.wsTrustedProxies(), config.wsExemptAddresses()));
        log.info("Access limits: exempt {}, trusted proxies {}, public connections at most {} ({} per client)",
                config.wsExemptAddresses(), config.wsTrustedProxies(), config.wsMaxConnections(),
                config.wsMaxConnectionsPerClient());
        // Constructed before the publisher: the server owns the ChannelGroup and the BOOK cache.
        // The pipeline is what GET /health reports (P15-7). With a database, /api serves the reports (P15-12);
        // the server owns the api and closes it when it stops.
        ApiService api = config.dbUrl() == null ? null : ApiService.forVenue(config);
        // With a database, /auth signs people in (P24-2); the server owns it and closes it when it stops.
        AuthRoutes auth = config.dbUrl() == null ? null : AuthRoutes.forVenue(config);
        // The admin and firm APIs (P24-7a), with a database only; they always need a session, enforced or not.
        ManagementRoutes management = auth == null ? null : auth.management(pipeline::session);
        if (management != null) {
            management.riskDesk(new RiskDesk(risk, riskSync, config.authSettings().enforced(), config.sessionSymbol()),
                    config.demoReset());
        }
        // The L3 channel (P23-2): the pipeline owns the builder; the server queues subscribe requests to it.
        WebSocketServer server = new WebSocketServer(config.port(), gateway, clock, resend, pipeline, api, ignition,
                access, pipeline.l3Publisher(), auth, management);
        WebSocketPublisher publisher = new WebSocketPublisher(server.getChannelGroup(), server.getBookFrameCache(),
                server.participants());

        // --- 4. Subscribers (must precede start). Independent consumers, each with its own
        // sequence (§3.4); an exception in one is logged and never stalls the engine. ------
        pipeline.outbound().handleEventsWith(publisher.executionHandler(), new TradeLogger());
        pipeline.snapshots().handleEventsWith(publisher.snapshotHandler(), new MarketDataService());

        // --- 5. Recover, open the session on the gateway's thread, then accept connections ---
        final SessionScheduler scheduler;
        final Reporter reporter;
        final Clearing clearing;
        final DatabaseRetention dbRetention;
        final RiskLoader riskLoader;
        try {
            SessionController sessions = VenueStartup.start(config, pipeline, server, gateway, Clock.systemUTC(), source,
                    riskSync);
            // From here the business day closes and opens by the calendar, on the scheduler's thread.
            scheduler = new SessionScheduler(sessions::roll, SessionScheduler.TICK_INTERVAL_MS);
            scheduler.start();
            // The external accounts, limits and wallets, while sign-in is enforced (P24-5), rebuilt from the last
            // cleared close, the ledger and the journal (P24-6).
            riskLoader = RiskLoader.forVenue(config, risk, pipeline.exposureHistory(), clock);
            if (riskLoader != null) riskLoader.start();
            if (riskLoader != null && management != null) management.onRiskChanged(riskLoader::refresh);
            // With a database, the journal flows into it on its own thread, off the critical path (P15-10).
            if (config.dbUrl() != null) {
                reporter = Reporter.forVenue(config, pipeline);
                pipeline.attachReporter(reporter);
                // End-of-day clearing on its own thread, woken when the Reporter records a close (P15-11).
                clearing = Clearing.forVenue(config, pipeline, reporter, clock);
                reporter.onRunPending(clearing::wake);
                pipeline.attachClearing(clearing);
                // Database retention on its own thread, woken after each COMPLETE run and once a day (P16-8).
                dbRetention = DatabaseRetention.forVenue(config, reporter, clearing, clock);
                clearing.onRunComplete(() -> {
                    dbRetention.requestRun();
                    if (riskLoader != null) riskLoader.refresh();   // the demo trades again once it has the result
                });
                pipeline.attachDatabaseRetention(dbRetention::status);
                dbRetentionRef.set(dbRetention);
                clearing.start();
                reporter.start();
                dbRetention.start();
            } else {
                reporter = null;
                clearing = null;
                dbRetention = null;
            }
        } catch (RuntimeException e) {
            // VenueStartup has stopped the server and shut the pipeline down.
            log.error("Startup refused: {}", e.getMessage(), e);
            System.exit(STARTUP_FAILED);
            return;
        }

        log.info("Exchange up. WebSocket endpoint: ws://localhost:{}/ws, health: http://localhost:{}/health{}{}",
                server.boundPort(), server.boundPort(),
                ignition == null ? "" : ", ignition: http://localhost:" + server.boundPort() + IgnitionService.PATH,
                api == null ? "" : ", reports: http://localhost:" + server.boundPort() + "/api/...");
        log.info("Submit an order:  {}", "{\"type\":\"NEW\",\"clOrdId\":1,\"side\":\"BUY\","
                + "\"price\":1500000,\"qty\":10,\"symbol\":\"ASML\"}");
        log.info("Cancel an order:  {}", "{\"type\":\"CANCEL\",\"clOrdId\":2,\"origClOrdId\":1}");
        log.info("Resend history:   {}", "{\"type\":\"RESEND\",\"fromSeq\":1}");
        log.info("Market by order:  {}", "{\"type\":\"L3_SUBSCRIBE\"}");
        log.info("Ctrl+C to stop.");

        awaitShutdown(scheduler, riskSync, riskLoader, dbRetention, clearing, reporter, server, pipeline, disk);
    }

    /**
     * Parks the main thread until the JVM is asked to exit, then stops input and drains the
     * pipeline (bounded) before closing the journal.
     */
    private static void awaitShutdown(SessionScheduler scheduler, StageSync riskSync, RiskLoader riskLoader,
                                      DatabaseRetention dbRetention, Clearing clearing, Reporter reporter,
                                      WebSocketServer server, JournaledPipeline pipeline, DiskGuard disk) throws InterruptedException {
        CountDownLatch shutdown = new CountDownLatch(1);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down...");
            boolean clean = false;
            try {
                scheduler.stop(SCHEDULER_STOP_TIMEOUT_MS);  // no more session commands
                server.stop();                // no new frames can enter the gateway; resend and /api stopped
                if (riskSync != null) {
                    riskSync.close();         // bounded; what it had left is read again at the next start
                }
                if (riskLoader != null) {
                    riskLoader.close();       // bounded; it only reads
                }
                if (dbRetention != null) {
                    dbRetention.stop();       // bounded; a batch in progress rolls back, the next start resumes the date
                }
                if (clearing != null) {
                    clearing.stop();          // a run in progress commits or rolls back; the next start finds it
                }
                if (reporter != null) {
                    reporter.stop();          // before the journal closes; the next start catches up from the checkpoint
                }
                clean = pipeline.shutdown();  // journal and apply everything, snapshot, drain, close
                disk.close();
            } catch (Exception e) {
                log.error("Error during shutdown", e);
            } finally {
                shutdown.countDown();
            }
            if (clean) {
                log.info("Shutdown complete.");
            } else {
                log.error("Shutdown incomplete: see the errors above.");
            }
        }, "shutdown-hook"));

        shutdown.await();
    }
}
