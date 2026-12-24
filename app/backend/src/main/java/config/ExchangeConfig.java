package config;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import auth.AuthSettings;
import clearing.DemoReset;
import event.BookSnapshotEvent;
import io.netty.util.NetUtil;
import model.Prices;

/**
 * Every setting of the exchange process (D9), read once at startup from environment
 * variables, each with a development default. Immutable.
 *
 * Production reads the process environment through {@link #fromEnvironment()}. Tests build
 * a config from a plain map through {@link #from(Map)}, so they never touch the process
 * environment. A blank value counts as unset. A malformed value fails fast with an
 * {@link IllegalArgumentException} naming the variable.
 *
 * No credential has a default, and {@link #toString()} never prints the database password or
 * either Alpaca key.
 */
public final class ExchangeConfig {

    public static final String EXCHANGE_PORT          = "EXCHANGE_PORT";
    public static final String EXCHANGE_DATA_DIR      = "EXCHANGE_DATA_DIR";
    public static final String AERON_DIR              = "AERON_DIR";
    public static final String SNAPSHOT_INTERVAL      = "SNAPSHOT_INTERVAL";
    public static final String SESSION_AUTO_OPEN      = "SESSION_AUTO_OPEN";
    public static final String DB_URL                 = "DB_URL";
    public static final String DB_USER                = "DB_USER";
    public static final String DB_PASSWORD            = "DB_PASSWORD";
    public static final String DB_MIGRATE_ON_START    = "DB_MIGRATE_ON_START";
    public static final String JOURNAL_TERM_LENGTH    = "JOURNAL_TERM_LENGTH";
    public static final String JOURNAL_SEGMENT_LENGTH = "JOURNAL_SEGMENT_LENGTH";
    public static final String ENGINE_IDLE_STRATEGY   = "ENGINE_IDLE_STRATEGY";
    public static final String JOURNAL_ARCHIVE_THREADING = "JOURNAL_ARCHIVE_THREADING";
    // P16-2: how the media driver and Archive threads idle, and how the three Disruptor rings wait.
    public static final String JOURNAL_IDLE_STRATEGY  = "JOURNAL_IDLE_STRATEGY";
    public static final String RING_WAIT_STRATEGY     = "RING_WAIT_STRATEGY";
    /** Journal retention (P16-7): closed business days kept, plus the current day. */
    public static final String JOURNAL_RETENTION_DAYS    = "JOURNAL_RETENTION_DAYS";
    /** Journal retention (P16-7): false freezes the journal (nothing purged). */
    public static final String JOURNAL_RETENTION_ENABLED = "JOURNAL_RETENTION_ENABLED";
    /** Database retention (P16-8): COMPLETE business dates whose detail rows are kept. */
    public static final String DB_RETENTION_DAYS       = "DB_RETENTION_DAYS";
    /** Database retention (P16-8): false keeps every detail row. */
    public static final String DB_RETENTION_ENABLED    = "DB_RETENTION_ENABLED";
    /** Database retention (P16-8): rows deleted per transaction. */
    public static final String DB_RETENTION_BATCH_ROWS = "DB_RETENTION_BATCH_ROWS";
    /** Database retention (P16-8): VACUUM (never FULL) the tables a pass deleted from. */
    public static final String DB_RETENTION_VACUUM     = "DB_RETENTION_VACUUM";
    /** Disk guard (P16-8): a WARN at most once an hour while free space is below this. */
    public static final String DISK_WARN_FREE_BYTES       = "DISK_WARN_FREE_BYTES";
    /** Disk guard (P16-8): NEW orders are refused while free space is below this; 0 turns the stop off. */
    public static final String DISK_STOP_FREE_BYTES       = "DISK_STOP_FREE_BYTES";
    /** Disk guard (P16-8): NEW is accepted again only at the stop value plus this. */
    public static final String DISK_STOP_HYSTERESIS_BYTES = "DISK_STOP_HYSTERESIS_BYTES";
    /** The Archive's low storage threshold (P16-8): no recording starts or extends at or below this. */
    public static final String JOURNAL_LOW_STORAGE_BYTES  = "JOURNAL_LOW_STORAGE_BYTES";
    // Public access limits (P16-9, D15 as replaced): three token buckets on every inbound frame of a non-exempt
    // connection (per channel, per client address, one venue-wide public bucket), the 1008 close, connection caps
    // at the upgrade, the trusted proxy for X-Forwarded-For, the exempt addresses and the public RESEND limits.
    public static final String WS_CHANNEL_RATE               = "WS_CHANNEL_RATE";
    public static final String WS_CHANNEL_BURST              = "WS_CHANNEL_BURST";
    public static final String WS_CLIENT_RATE                = "WS_CLIENT_RATE";
    public static final String WS_CLIENT_BURST               = "WS_CLIENT_BURST";
    public static final String WS_PUBLIC_RATE                = "WS_PUBLIC_RATE";
    public static final String WS_PUBLIC_BURST               = "WS_PUBLIC_BURST";
    public static final String WS_OVER_LIMIT_CLOSE_MS        = "WS_OVER_LIMIT_CLOSE_MS";
    public static final String WS_MAX_CONNECTIONS            = "WS_MAX_CONNECTIONS";
    public static final String WS_MAX_CONNECTIONS_PER_CLIENT = "WS_MAX_CONNECTIONS_PER_CLIENT";
    public static final String WS_IDLE_CLIENTS_MAX           = "WS_IDLE_CLIENTS_MAX";
    public static final String WS_TRUSTED_PROXIES            = "WS_TRUSTED_PROXIES";
    public static final String WS_EXEMPT_ADDRESSES           = "WS_EXEMPT_ADDRESSES";
    public static final String RESEND_PUBLIC_MAX_PENDING     = "RESEND_PUBLIC_MAX_PENDING";
    public static final String RESEND_PUBLIC_INTERVAL_MS     = "RESEND_PUBLIC_INTERVAL_MS";
    public static final String RESEND_PUBLIC_MAX_EVENTS      = "RESEND_PUBLIC_MAX_EVENTS";
    /** BOOK depth (P22-5, D6): levels per side each snapshot slot holds and every BOOK frame carries at most. */
    public static final String BOOK_DEPTH_LEVELS             = "BOOK_DEPTH_LEVELS";
    /** CREDO Demo's start values (P24-7a-2): whole dollars, and shares of the session symbol. */
    public static final String DEMO_START_CASH           = "DEMO_START_CASH";
    public static final String DEMO_START_POSITION       = "DEMO_START_POSITION";
    // Authentication (P24-2). Durations in milliseconds. Every key blank means its default.
    public static final String AUTH_ENFORCED             = "AUTH_ENFORCED";
    public static final String AUTH_ALLOWED_ORIGINS      = "AUTH_ALLOWED_ORIGINS";
    public static final String AUTH_SESSION_IDLE_MS      = "AUTH_SESSION_IDLE_MS";
    public static final String AUTH_SESSION_MAX_MS       = "AUTH_SESSION_MAX_MS";
    public static final String AUTH_ADMIN_IDLE_MS        = "AUTH_ADMIN_IDLE_MS";
    public static final String AUTH_ADMIN_MAX_MS         = "AUTH_ADMIN_MAX_MS";
    public static final String AUTH_DEMO_IDLE_MS         = "AUTH_DEMO_IDLE_MS";
    public static final String AUTH_DEMO_MAX_MS          = "AUTH_DEMO_MAX_MS";
    /** Demo sessions per client address an hour. */
    public static final String AUTH_DEMO_RATE_PER_HOUR   = "AUTH_DEMO_RATE_PER_HOUR";
    public static final String AUTH_SETUP_LINK_TTL_MS    = "AUTH_SETUP_LINK_TTL_MS";
    /** Credential checks (sign-in, setup, enrolment) per client address a minute, and their burst. */
    public static final String AUTH_LOGIN_RATE           = "AUTH_LOGIN_RATE";
    public static final String AUTH_LOGIN_BURST          = "AUTH_LOGIN_BURST";
    /** Sign-ins per email a minute, and their burst. */
    public static final String AUTH_EMAIL_RATE           = "AUTH_EMAIL_RATE";
    public static final String AUTH_EMAIL_BURST          = "AUTH_EMAIL_BURST";
    /** Every /auth request venue-wide, a second, and the burst. */
    public static final String AUTH_PUBLIC_RATE          = "AUTH_PUBLIC_RATE";
    public static final String AUTH_PUBLIC_BURST         = "AUTH_PUBLIC_BURST";
    public static final String AUTH_LOCKOUT_FAILURES     = "AUTH_LOCKOUT_FAILURES";
    public static final String AUTH_LOCKOUT_MS           = "AUTH_LOCKOUT_MS";
    // Session reference data (P15-8). With DB_URL set, the database supplies all but the symbol, which names its row.
    public static final String SESSION_SYMBOL        = "SESSION_SYMBOL";
    public static final String SESSION_TICK_SIZE      = "SESSION_TICK_SIZE";
    public static final String SESSION_LOT_SIZE       = "SESSION_LOT_SIZE";
    public static final String SESSION_PRICE_SCALE    = "SESSION_PRICE_SCALE";
    public static final String SESSION_TIME_ZONE      = "SESSION_TIME_ZONE";
    // The ignition price (P16-3): the venue fetches the market open from Alpaca, so no browser holds the keys.
    public static final String ALPACA_KEY_ID          = "ALPACA_KEY_ID";
    public static final String ALPACA_SECRET_KEY      = "ALPACA_SECRET_KEY";
    public static final String ALPACA_DATA_URL        = "ALPACA_DATA_URL";

    /**
     * How an agent thread idles when it has no work. Used for the engine agent (P15-4,
     * {@code ENGINE_IDLE_STRATEGY}) and for the media driver and Archive threads (P16-2,
     * {@code JOURNAL_IDLE_STRATEGY}). BACKOFF, the default, spins and yields briefly after
     * activity, then parks for up to 1 ms, so an idle venue uses almost no CPU on a shared host.
     * For the journal threads BACKOFF means Aeron's own default, left untouched. BUSY_SPIN burns a
     * core per thread.
     */
    public enum EngineIdle {
        BACKOFF("backoff"), SLEEPING("sleeping"), YIELDING("yielding"), BUSY_SPIN("busy-spin");

        private final String value;

        EngineIdle(String value) { this.value = value; }

        /** The environment variable's spelling. */
        public String value() { return value; }
    }

    /**
     * How the Archive runs its work (P15-13). SHARED, the default, runs the conductor, recorder and
     * replayer on one thread. DEDICATED gives each its own thread (three in all, each with Aeron's
     * default backoff idle), so replays such as a catching-up Reporter's never share a thread with
     * recording, at the cost of two more threads.
     */
    public enum ArchiveThreading {
        SHARED("shared"), DEDICATED("dedicated");

        private final String value;

        ArchiveThreading(String value) { this.value = value; }

        /** The environment variable's spelling. */
        public String value() { return value; }
    }

    /**
     * How the consumers of the inbound, outbound and snapshot Disruptor rings wait for the next
     * event (P16-2). BLOCKING, the default, parks on a lock and condition, so an idle consumer
     * costs no CPU but each wake-up goes through the scheduler. YIELDING spins briefly, then
     * yields, and BUSY_SPIN spins: both keep each of the six consumer threads on a core while
     * idle, which four cores cannot spare alongside a spinning engine.
     */
    public enum RingWait {
        BLOCKING("blocking"), YIELDING("yielding"), BUSY_SPIN("busy-spin");

        private final String value;

        RingWait(String value) { this.value = value; }

        /** The environment variable's spelling. */
        public String value() { return value; }
    }

    public static final int    DEFAULT_PORT                   = 8080;
    public static final long   DEFAULT_SNAPSHOT_INTERVAL      = 10_000L;
    /** 256 KiB: about 2,700 NEW commands per term, so three terms buffer about 8 inbound rings. */
    public static final int    DEFAULT_JOURNAL_TERM_LENGTH    = 256 * 1024;
    /** 16 MiB. The Archive preallocates every segment file to this size, so it stays small. */
    public static final int    DEFAULT_JOURNAL_SEGMENT_LENGTH = 16 * 1024 * 1024;
    public static final int    DEFAULT_JOURNAL_RETENTION_DAYS = 2;
    public static final int    MAX_JOURNAL_RETENTION_DAYS     = 366;
    public static final int    DEFAULT_DB_RETENTION_DAYS      = 14;
    public static final int    MAX_DB_RETENTION_DAYS          = 3_660;
    public static final int    DEFAULT_DB_RETENTION_BATCH_ROWS = 5_000;
    public static final int    MIN_DB_RETENTION_BATCH_ROWS    = 100;
    public static final int    MAX_DB_RETENTION_BATCH_ROWS    = 100_000;
    private static final long  GIB                            = 1024L * 1024L * 1024L;
    public static final long   DEFAULT_DISK_WARN_FREE_BYTES   = 15L * GIB;
    public static final long   DEFAULT_DISK_STOP_FREE_BYTES   = 5L * GIB;
    public static final long   DEFAULT_DISK_STOP_HYSTERESIS_BYTES = GIB;
    public static final long   DEFAULT_JOURNAL_LOW_STORAGE_BYTES  = GIB;

    public static final int    DEFAULT_WS_CHANNEL_RATE        = 10;
    public static final int    DEFAULT_WS_CHANNEL_BURST       = 30;
    public static final int    DEFAULT_WS_CLIENT_RATE         = 10;
    public static final int    DEFAULT_WS_CLIENT_BURST        = 30;
    public static final int    DEFAULT_WS_PUBLIC_RATE         = 20;
    public static final int    DEFAULT_WS_PUBLIC_BURST        = 100;
    public static final int    MAX_WS_RATE_OR_BURST           = 1_000_000;
    public static final int    DEFAULT_WS_OVER_LIMIT_CLOSE_MS = 5_000;
    public static final int    DEFAULT_WS_MAX_CONNECTIONS     = 200;
    public static final int    DEFAULT_WS_MAX_CONNECTIONS_PER_CLIENT = 10;
    public static final int    DEFAULT_WS_IDLE_CLIENTS_MAX    = 4_096;
    /** Loopback by default, so a development venue, its bots and every local test run as before (P16-9). */
    public static final String DEFAULT_WS_EXEMPT_ADDRESSES    = "127.0.0.1,::1";
    public static final int    DEFAULT_RESEND_PUBLIC_MAX_PENDING = 1;
    /** The size of the resend service's venue-wide exempt pool ({@code net.ResendService.MAX_PENDING}). */
    public static final int    MAX_RESEND_PUBLIC_MAX_PENDING  = 4;
    public static final long   DEFAULT_RESEND_PUBLIC_INTERVAL_MS = 60_000L;
    public static final long   MAX_RESEND_PUBLIC_INTERVAL_MS  = 86_400_000L;
    public static final int    DEFAULT_RESEND_PUBLIC_MAX_EVENTS  = 10_000;
    public static final int    DEFAULT_BOOK_DEPTH_LEVELS      = BookSnapshotEvent.DEFAULT_DEPTH_LEVELS;
    public static final int    MIN_BOOK_DEPTH_LEVELS          = BookSnapshotEvent.MIN_DEPTH_LEVELS;
    public static final int    MAX_BOOK_DEPTH_LEVELS          = BookSnapshotEvent.MAX_CONFIGURABLE_DEPTH_LEVELS;

    public static final String DEFAULT_SESSION_SYMBOL        = "ASML";
    public static final long   DEFAULT_SESSION_TICK_SIZE      = 100L;
    public static final long   DEFAULT_SESSION_LOT_SIZE       = 1L;
    public static final long   DEFAULT_SESSION_PRICE_SCALE    = 10_000L;
    /** The business day follows New York: the terminal's market data is US equities (Alpaca). */
    public static final String DEFAULT_SESSION_TIME_ZONE      = "America/New_York";
    /** Alpaca's market data API. Tests point {@code ALPACA_DATA_URL} at a local stub. */
    public static final String DEFAULT_ALPACA_DATA_URL        = "https://data.alpaca.markets";

    /** Aeron's bounds for both term and segment lengths (64 KiB to 1 GiB, powers of two). */
    static final int MIN_LENGTH = 64 * 1024;
    static final int MAX_LENGTH = 1024 * 1024 * 1024;

    /** A password parameter in a JDBC URL, which {@link #toString()} masks. */
    private static final Pattern URL_PASSWORD = Pattern.compile("(?i)([?&]password=)[^&]*");

    private final int     port;
    private final Path    dataDir;
    private final Path    aeronDir;
    private final long    snapshotInterval;
    private final boolean sessionAutoOpen;
    private final String  dbUrl;
    private final String  dbUser;
    private final String  dbPassword;
    private final boolean dbMigrateOnStart;
    private final int     journalTermLength;
    private final int     journalSegmentLength;
    private final EngineIdle engineIdle;
    private final ArchiveThreading archiveThreading;
    private final EngineIdle journalIdle;
    private final RingWait ringWait;
    private final int     journalRetentionDays;
    private final boolean journalRetentionEnabled;
    private final int     dbRetentionDays;
    private final boolean dbRetentionEnabled;
    private final int     dbRetentionBatchRows;
    private final boolean dbRetentionVacuum;
    private final long    diskWarnFreeBytes;
    private final long    diskStopFreeBytes;
    private final long    diskStopHysteresisBytes;
    private final long    journalLowStorageBytes;
    private final String  sessionSymbol;
    private final long    sessionTickSize;
    private final long    sessionLotSize;
    private final long    sessionPriceScale;
    private final ZoneId  sessionTimeZone;
    private final String  alpacaKeyId;
    private final String  alpacaSecretKey;
    private final String  alpacaDataUrl;
    private final int     wsChannelRate;
    private final int     wsChannelBurst;
    private final int     wsClientRate;
    private final int     wsClientBurst;
    private final int     wsPublicRate;
    private final int     wsPublicBurst;
    private final int     wsOverLimitCloseMillis;
    private final int     wsMaxConnections;
    private final int     wsMaxConnectionsPerClient;
    private final int     wsIdleClientsMax;
    private final List<String> wsTrustedProxies;
    private final List<String> wsExemptAddresses;
    private final int     resendPublicMaxPending;
    private final long    resendPublicIntervalMillis;
    private final int     resendPublicMaxEvents;
    private final int     bookDepthLevels;
    private final AuthSettings authSettings;
    private final DemoReset demoReset;

    private ExchangeConfig(Map<String, String> env) {
        this.port                 = intValue(env, EXCHANGE_PORT, DEFAULT_PORT, 1, 65_535);
        this.dataDir              = pathValue(env, EXCHANGE_DATA_DIR, Path.of("data"));
        this.aeronDir             = pathValue(env, AERON_DIR,
                Path.of(System.getProperty("java.io.tmpdir"), "aeron-exchange"));
        this.snapshotInterval     = longValue(env, SNAPSHOT_INTERVAL, DEFAULT_SNAPSHOT_INTERVAL, 1L);
        this.sessionAutoOpen      = booleanValue(env, SESSION_AUTO_OPEN, true);
        this.dbUrl                = stringValue(env, DB_URL, null);
        this.dbUser               = stringValue(env, DB_USER, null);
        this.dbPassword           = stringValue(env, DB_PASSWORD, null);
        this.dbMigrateOnStart     = booleanValue(env, DB_MIGRATE_ON_START, true);
        this.journalTermLength    = lengthValue(env, JOURNAL_TERM_LENGTH, DEFAULT_JOURNAL_TERM_LENGTH);
        this.journalSegmentLength = lengthValue(env, JOURNAL_SEGMENT_LENGTH, DEFAULT_JOURNAL_SEGMENT_LENGTH);
        this.engineIdle           = engineIdleValue(env, ENGINE_IDLE_STRATEGY, EngineIdle.BACKOFF);
        this.archiveThreading     = archiveThreadingValue(env, JOURNAL_ARCHIVE_THREADING, ArchiveThreading.SHARED);
        this.journalIdle          = engineIdleValue(env, JOURNAL_IDLE_STRATEGY, EngineIdle.BACKOFF);
        this.ringWait             = ringWaitValue(env, RING_WAIT_STRATEGY, RingWait.BLOCKING);
        this.journalRetentionDays = intValue(env, JOURNAL_RETENTION_DAYS, DEFAULT_JOURNAL_RETENTION_DAYS, 0,
                MAX_JOURNAL_RETENTION_DAYS);
        this.journalRetentionEnabled = booleanValue(env, JOURNAL_RETENTION_ENABLED, true);
        this.dbRetentionDays      = intValue(env, DB_RETENTION_DAYS, DEFAULT_DB_RETENTION_DAYS, 0, MAX_DB_RETENTION_DAYS);
        this.dbRetentionEnabled   = booleanValue(env, DB_RETENTION_ENABLED, true);
        this.dbRetentionBatchRows = intValue(env, DB_RETENTION_BATCH_ROWS, DEFAULT_DB_RETENTION_BATCH_ROWS,
                MIN_DB_RETENTION_BATCH_ROWS, MAX_DB_RETENTION_BATCH_ROWS);
        this.dbRetentionVacuum    = booleanValue(env, DB_RETENTION_VACUUM, true);
        this.diskWarnFreeBytes    = longValue(env, DISK_WARN_FREE_BYTES, DEFAULT_DISK_WARN_FREE_BYTES, 0L);
        this.diskStopFreeBytes    = longValue(env, DISK_STOP_FREE_BYTES, DEFAULT_DISK_STOP_FREE_BYTES, 0L);
        this.diskStopHysteresisBytes = longValue(env, DISK_STOP_HYSTERESIS_BYTES,
                DEFAULT_DISK_STOP_HYSTERESIS_BYTES, 0L);
        this.journalLowStorageBytes = longValue(env, JOURNAL_LOW_STORAGE_BYTES, DEFAULT_JOURNAL_LOW_STORAGE_BYTES, 0L);
        this.sessionSymbol        = symbolValue(env, SESSION_SYMBOL, DEFAULT_SESSION_SYMBOL);
        this.sessionTickSize      = longValue(env, SESSION_TICK_SIZE, DEFAULT_SESSION_TICK_SIZE, 1L);
        this.sessionLotSize       = longValue(env, SESSION_LOT_SIZE, DEFAULT_SESSION_LOT_SIZE, 1L);
        this.sessionPriceScale    = longValue(env, SESSION_PRICE_SCALE, DEFAULT_SESSION_PRICE_SCALE, 1L);
        this.sessionTimeZone      = zoneValue(env, SESSION_TIME_ZONE, DEFAULT_SESSION_TIME_ZONE);
        this.alpacaKeyId          = stringValue(env, ALPACA_KEY_ID, null);
        this.alpacaSecretKey      = stringValue(env, ALPACA_SECRET_KEY, null);
        this.alpacaDataUrl        = baseUrlValue(env, ALPACA_DATA_URL, DEFAULT_ALPACA_DATA_URL);
        this.wsChannelRate        = intValue(env, WS_CHANNEL_RATE, DEFAULT_WS_CHANNEL_RATE, 1, MAX_WS_RATE_OR_BURST);
        this.wsChannelBurst       = intValue(env, WS_CHANNEL_BURST, DEFAULT_WS_CHANNEL_BURST, 1, MAX_WS_RATE_OR_BURST);
        this.wsClientRate         = intValue(env, WS_CLIENT_RATE, DEFAULT_WS_CLIENT_RATE, 1, MAX_WS_RATE_OR_BURST);
        this.wsClientBurst        = intValue(env, WS_CLIENT_BURST, DEFAULT_WS_CLIENT_BURST, 1, MAX_WS_RATE_OR_BURST);
        this.wsPublicRate         = intValue(env, WS_PUBLIC_RATE, DEFAULT_WS_PUBLIC_RATE, 1, MAX_WS_RATE_OR_BURST);
        this.wsPublicBurst        = intValue(env, WS_PUBLIC_BURST, DEFAULT_WS_PUBLIC_BURST, 1, MAX_WS_RATE_OR_BURST);
        this.wsOverLimitCloseMillis = intValue(env, WS_OVER_LIMIT_CLOSE_MS, DEFAULT_WS_OVER_LIMIT_CLOSE_MS,
                1_000, 600_000);
        this.wsMaxConnections     = intValue(env, WS_MAX_CONNECTIONS, DEFAULT_WS_MAX_CONNECTIONS, 1, 100_000);
        this.wsMaxConnectionsPerClient = intValue(env, WS_MAX_CONNECTIONS_PER_CLIENT,
                Math.min(DEFAULT_WS_MAX_CONNECTIONS_PER_CLIENT, wsMaxConnections), 1, wsMaxConnections);
        this.wsIdleClientsMax     = intValue(env, WS_IDLE_CLIENTS_MAX, DEFAULT_WS_IDLE_CLIENTS_MAX, 16, 1_000_000);
        this.wsTrustedProxies     = addressListValue(env, WS_TRUSTED_PROXIES, "");
        this.wsExemptAddresses    = addressListValue(env, WS_EXEMPT_ADDRESSES, DEFAULT_WS_EXEMPT_ADDRESSES);
        this.resendPublicMaxPending = intValue(env, RESEND_PUBLIC_MAX_PENDING, DEFAULT_RESEND_PUBLIC_MAX_PENDING,
                0, MAX_RESEND_PUBLIC_MAX_PENDING);
        this.resendPublicIntervalMillis = longValue(env, RESEND_PUBLIC_INTERVAL_MS, DEFAULT_RESEND_PUBLIC_INTERVAL_MS,
                0L);
        if (resendPublicIntervalMillis > MAX_RESEND_PUBLIC_INTERVAL_MS) {
            throw new IllegalArgumentException(RESEND_PUBLIC_INTERVAL_MS + " must be at most "
                    + MAX_RESEND_PUBLIC_INTERVAL_MS + ": " + resendPublicIntervalMillis);
        }
        this.resendPublicMaxEvents = intValue(env, RESEND_PUBLIC_MAX_EVENTS, DEFAULT_RESEND_PUBLIC_MAX_EVENTS,
                1, 10_000_000);
        this.bookDepthLevels      = intValue(env, BOOK_DEPTH_LEVELS, DEFAULT_BOOK_DEPTH_LEVELS,
                MIN_BOOK_DEPTH_LEVELS, MAX_BOOK_DEPTH_LEVELS);
        this.authSettings = authValue(env);
        this.demoReset = demoValue(env);
        for (String address : wsExemptAddresses) {
            if (wsTrustedProxies.contains(address)) {
                // A connection from the trusted proxy carries any client's traffic: exempting it would exempt everyone.
                throw new IllegalArgumentException(address + " is in both " + WS_EXEMPT_ADDRESSES + " and "
                        + WS_TRUSTED_PROXIES + ": a connection from the trusted proxy is never exempt");
            }
        }
        if ((alpacaKeyId == null) != (alpacaSecretKey == null)) {
            String missing = alpacaKeyId == null ? ALPACA_KEY_ID : ALPACA_SECRET_KEY;
            String present = alpacaKeyId == null ? ALPACA_SECRET_KEY : ALPACA_KEY_ID;
            throw new IllegalArgumentException(present + " is set but " + missing
                    + " is not: set both for the ignition price, or neither to run without it");
        }
        if (diskStopFreeBytes > 0 && diskStopFreeBytes > diskWarnFreeBytes) {
            throw new IllegalArgumentException(DISK_STOP_FREE_BYTES + "=" + diskStopFreeBytes + " is above "
                    + DISK_WARN_FREE_BYTES + "=" + diskWarnFreeBytes + ": the warning must come before the stop");
        }
        if (journalLowStorageBytes < journalSegmentLength) {
            throw new IllegalArgumentException(JOURNAL_LOW_STORAGE_BYTES + "=" + journalLowStorageBytes
                    + " is smaller than one journal segment (" + JOURNAL_SEGMENT_LENGTH + "=" + journalSegmentLength + ")");
        }
        if (diskStopFreeBytes > 0 && journalLowStorageBytes >= diskStopFreeBytes) {
            throw new IllegalArgumentException(JOURNAL_LOW_STORAGE_BYTES + "=" + journalLowStorageBytes
                    + " must be below " + DISK_STOP_FREE_BYTES + "=" + diskStopFreeBytes
                    + ", so a venue restarted while NEW is refused can still start and free space");
        }
        if (journalSegmentLength < journalTermLength) {
            throw new IllegalArgumentException(JOURNAL_SEGMENT_LENGTH + "=" + journalSegmentLength
                    + " is smaller than " + JOURNAL_TERM_LENGTH + "=" + journalTermLength);
        }
    }

    /** Reads the process environment. */
    public static ExchangeConfig fromEnvironment() {
        return from(System.getenv());
    }

    /** Reads the given variables; anything absent or blank takes its default. */
    public static ExchangeConfig from(Map<String, String> env) {
        return new ExchangeConfig(env);
    }

    /** Port the WebSocket and HTTP server listens on. */
    public int port() { return port; }

    /** Persistent data directory, absolute: Archive recordings and snapshots. */
    public Path dataDir() { return dataDir; }

    /** The Archive's directory under the data directory. Never cleared automatically. */
    public Path archiveDir() { return dataDir.resolve("archive"); }

    /** Engine snapshots under the data directory (P15-5). */
    public Path snapshotDir() { return dataDir.resolve("snapshots"); }

    /** Media driver working directory, absolute. Recreated when a driver starts. */
    public Path aeronDir() { return aeronDir; }

    /** Applied inbound commands between periodic snapshots. */
    public long snapshotInterval() { return snapshotInterval; }

    /** Whether the session opens automatically at startup (P15-8). */
    public boolean sessionAutoOpen() { return sessionAutoOpen; }

    /**
     * The session's symbol: 1 to 8 of {@code [A-Z0-9.]}. The tick, lot and scale below are only
     * checked to be positive here; whether the engine honours them is {@code engine.SessionRules}'
     * decision, applied at startup before any session command is issued.
     */
    public String sessionSymbol() { return sessionSymbol; }

    /** The session's tick size in units of $0.0001. */
    public long sessionTickSize() { return sessionTickSize; }

    /** The session's lot size. */
    public long sessionLotSize() { return sessionLotSize; }

    /** The session's price scale (units per dollar). */
    public long sessionPriceScale() { return sessionPriceScale; }

    /** The time zone whose calendar date is the business date. */
    public ZoneId sessionTimeZone() { return sessionTimeZone; }

    /**
     * JDBC URL of the venue's database, or null when unset. Unset means the venue runs without a
     * database and takes its session reference data from configuration. It may carry a password
     * parameter, so log {@link #toString()}, never this value.
     */
    public String dbUrl() { return dbUrl; }

    /** Database user, or null when unset. */
    public String dbUser() { return dbUser; }

    /** Database password, or null when unset. */
    public String dbPassword() { return dbPassword; }

    /** Whether startup applies pending migrations; false only validates (they ran as a pre-deploy command). */
    public boolean dbMigrateOnStart() { return dbMigrateOnStart; }

    /** Term buffer length of the journal's IPC streams, in bytes. */
    public int journalTermLength() { return journalTermLength; }

    /** Archive segment file length, in bytes. */
    public int journalSegmentLength() { return journalSegmentLength; }

    /** The engine agent's idle strategy. */
    public EngineIdle engineIdle() { return engineIdle; }

    /** How the Archive runs its conductor, recorder and replayer. */
    public ArchiveThreading archiveThreading() { return archiveThreading; }

    /** The media driver's and the Archive's idle strategy; BACKOFF keeps Aeron's default. */
    public EngineIdle journalIdle() { return journalIdle; }

    /** The wait strategy of every consumer of the three Disruptor rings. */
    public RingWait ringWait() { return ringWait; }

    /**
     * Closed business days the journal keeps besides the current day (P16-7, D14): retention's window
     * starts at the close of the day before them. 0 keeps only the current day (the snapshot and
     * Reporter floors still apply); a nightly database backup can resume only with 1 or more.
     */
    public int journalRetentionDays() { return journalRetentionDays; }

    /** Whether journal retention purges anything (P16-7); false freezes the journal. */
    public boolean journalRetentionEnabled() { return journalRetentionEnabled; }

    /**
     * COMPLETE business dates whose detail rows the database keeps (P16-8, D14): a date is purged once at
     * least this many COMPLETE dates are newer than it. 0 purges each date as soon as it is COMPLETE.
     */
    public int dbRetentionDays() { return dbRetentionDays; }

    /** Whether database retention deletes anything (P16-8). */
    public boolean dbRetentionEnabled() { return dbRetentionEnabled; }

    /** Rows deleted per transaction by database retention (P16-8). */
    public int dbRetentionBatchRows() { return dbRetentionBatchRows; }

    /** Whether database retention VACUUMs (never FULL) each table it deleted from (P16-8). */
    public boolean dbRetentionVacuum() { return dbRetentionVacuum; }

    /** Free bytes on the data directory's filesystem below which the disk guard WARNs (P16-8). */
    public long diskWarnFreeBytes() { return diskWarnFreeBytes; }

    /** Free bytes below which NEW orders are refused at the gateway (P16-8); 0 turns the stop off. */
    public long diskStopFreeBytes() { return diskStopFreeBytes; }

    /** How far above the stop value free space must rise before NEW is accepted again (P16-8). */
    public long diskStopHysteresisBytes() { return diskStopHysteresisBytes; }

    /** The Archive's low storage threshold (P16-8): recordings cannot start or extend at or below it. */
    public long journalLowStorageBytes() { return journalLowStorageBytes; }

    /** Alpaca key id, or null when unset. A credential: log {@link #toString()}, never this value. */
    public String alpacaKeyId() { return alpacaKeyId; }

    /** Alpaca secret key, or null when unset. A credential: log {@link #toString()}, never this value. */
    public String alpacaSecretKey() { return alpacaSecretKey; }

    /** Base URL of Alpaca's market data API, without a trailing slash. */
    public String alpacaDataUrl() { return alpacaDataUrl; }

    /** Whether both Alpaca keys are set, so the venue serves {@code /market/ignition} (P16-3). */
    public boolean ignitionEnabled() { return alpacaKeyId != null; }

    /** Per channel token bucket (P16-9): frames a second. */
    public int wsChannelRate() { return wsChannelRate; }

    /** Per channel token bucket (P16-9): burst. */
    public int wsChannelBurst() { return wsChannelBurst; }

    /** Per client address token bucket (P16-9): frames a second. */
    public int wsClientRate() { return wsClientRate; }

    /** Per client address token bucket (P16-9): burst. */
    public int wsClientBurst() { return wsClientBurst; }

    /** The venue-wide public bucket shared by every non-exempt client (P16-9): frames a second. */
    public int wsPublicRate() { return wsPublicRate; }

    /** The venue-wide public bucket (P16-9): burst. */
    public int wsPublicBurst() { return wsPublicBurst; }

    /** A channel over its own or its client's limit for this long is closed with 1008 (P16-9). */
    public int wsOverLimitCloseMillis() { return wsOverLimitCloseMillis; }

    /** Open non-exempt WebSocket connections, venue-wide, at most (P16-9). */
    public int wsMaxConnections() { return wsMaxConnections; }

    /** Open WebSocket connections per client address, at most (P16-9). */
    public int wsMaxConnectionsPerClient() { return wsMaxConnectionsPerClient; }

    /** Client addresses remembered after their last connection closed, at most (P16-9). */
    public int wsIdleClientsMax() { return wsIdleClientsMax; }

    /** Socket addresses whose X-Forwarded-For is honoured (P16-9): canonical IP literals, possibly none. */
    public List<String> wsTrustedProxies() { return wsTrustedProxies; }

    /** Socket addresses exempt from every access limit (P16-9): canonical IP literals, possibly none. */
    public List<String> wsExemptAddresses() { return wsExemptAddresses; }

    /** Public RESEND requests queued or being served at once (P16-9); 0 refuses every public RESEND. */
    public int resendPublicMaxPending() { return resendPublicMaxPending; }

    /** At most one public RESEND per client address in this many milliseconds (P16-9). */
    public long resendPublicIntervalMillis() { return resendPublicIntervalMillis; }

    /** A public RESEND is served from at most this many events before the newest (P16-9). */
    public int resendPublicMaxEvents() { return resendPublicMaxEvents; }

    /** Levels per side a BOOK snapshot holds (P22-5); fixed at start-up, sizes every snapshot slot. */
    public int bookDepthLevels() { return bookDepthLevels; }

    /** The {@code AUTH_*} settings (P24-2); holds no secret. */
    public AuthSettings authSettings() { return authSettings; }

    /**
     * What CREDO Demo's account is reset to (P24-7a-2), or null while sign-in is not enforced: nothing of the demo's is
     * then written or cancelled.
     */
    public DemoReset demoReset() { return demoReset; }

    @Override
    public String toString() {
        return "ExchangeConfig{port=" + port
                + ", dataDir=" + dataDir
                + ", aeronDir=" + aeronDir
                + ", snapshotInterval=" + snapshotInterval
                + ", sessionAutoOpen=" + sessionAutoOpen
                + ", dbUrl=" + (dbUrl == null ? "<unset>" : URL_PASSWORD.matcher(dbUrl).replaceAll("$1***"))
                + ", dbUser=" + (dbUser == null ? "<unset>" : dbUser)
                + ", dbPassword=" + (dbPassword == null ? "<unset>" : "***")
                + ", dbMigrateOnStart=" + dbMigrateOnStart
                + ", journalTermLength=" + journalTermLength
                + ", journalSegmentLength=" + journalSegmentLength
                + ", engineIdle=" + engineIdle.value()
                + ", archiveThreading=" + archiveThreading.value()
                + ", journalIdle=" + journalIdle.value()
                + ", ringWait=" + ringWait.value()
                + ", journalRetentionDays=" + journalRetentionDays
                + ", journalRetentionEnabled=" + journalRetentionEnabled
                + ", dbRetentionDays=" + dbRetentionDays
                + ", dbRetentionEnabled=" + dbRetentionEnabled
                + ", dbRetentionBatchRows=" + dbRetentionBatchRows
                + ", dbRetentionVacuum=" + dbRetentionVacuum
                + ", diskWarnFreeBytes=" + diskWarnFreeBytes
                + ", diskStopFreeBytes=" + diskStopFreeBytes
                + ", diskStopHysteresisBytes=" + diskStopHysteresisBytes
                + ", journalLowStorageBytes=" + journalLowStorageBytes
                + ", sessionSymbol=" + sessionSymbol
                + ", sessionTickSize=" + sessionTickSize
                + ", sessionLotSize=" + sessionLotSize
                + ", sessionPriceScale=" + sessionPriceScale
                + ", sessionTimeZone=" + sessionTimeZone
                + ", alpacaKeyId=" + (alpacaKeyId == null ? "<unset>" : "***")
                + ", alpacaSecretKey=" + (alpacaSecretKey == null ? "<unset>" : "***")
                + ", alpacaDataUrl=" + alpacaDataUrl
                + ", wsChannel=" + wsChannelRate + "/s burst " + wsChannelBurst
                + ", wsClient=" + wsClientRate + "/s burst " + wsClientBurst
                + ", wsPublic=" + wsPublicRate + "/s burst " + wsPublicBurst
                + ", wsOverLimitCloseMillis=" + wsOverLimitCloseMillis
                + ", wsMaxConnections=" + wsMaxConnections
                + ", wsMaxConnectionsPerClient=" + wsMaxConnectionsPerClient
                + ", wsIdleClientsMax=" + wsIdleClientsMax
                + ", wsTrustedProxies=" + wsTrustedProxies
                + ", wsExemptAddresses=" + wsExemptAddresses
                + ", resendPublicMaxPending=" + resendPublicMaxPending
                + ", resendPublicIntervalMillis=" + resendPublicIntervalMillis
                + ", resendPublicMaxEvents=" + resendPublicMaxEvents
                + ", bookDepthLevels=" + bookDepthLevels
                + ", authEnforced=" + authSettings.enforced()
                + ", authAllowedOrigins=" + authSettings.allowedOrigins()
                + '}';
    }

    // --- parsing ---

    private static String raw(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null) return null;
        value = value.trim();
        return value.isEmpty() ? null : value;
    }

    private static String stringValue(Map<String, String> env, String name, String fallback) {
        String value = raw(env, name);
        return value == null ? fallback : value;
    }

    private static String symbolValue(Map<String, String> env, String name, String fallback) {
        String value = stringValue(env, name, fallback);
        if (!value.matches("[A-Z0-9.]{1,8}")) {
            throw new IllegalArgumentException(name + " must be 1 to 8 characters of A-Z, 0-9 and '.': " + value);
        }
        return value;
    }

    private static ZoneId zoneValue(Map<String, String> env, String name, String fallback) {
        String value = stringValue(env, name, fallback);
        try {
            return ZoneId.of(value);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException(name + " is not a time zone id: " + value, e);
        }
    }

    /** An absolute http or https URL with a host and no query or fragment; a trailing slash is dropped. */
    private static String baseUrlValue(Map<String, String> env, String name, String fallback) {
        String value = stringValue(env, name, fallback);
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(name + " is not a URL: " + value);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(name + " must be an http or https URL with a host and no query: " + value);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static Path pathValue(Map<String, String> env, String name, Path fallback) {
        String value = raw(env, name);
        return (value == null ? fallback : Path.of(value)).toAbsolutePath().normalize();
    }

    private static long longValue(Map<String, String> env, String name, long fallback, long min) {
        String value = raw(env, name);
        if (value == null) return fallback;
        long parsed;
        try {
            parsed = Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " is not a whole number: " + value);
        }
        if (parsed < min) {
            throw new IllegalArgumentException(name + " must be at least " + min + ": " + value);
        }
        return parsed;
    }

    private static int intValue(Map<String, String> env, String name, int fallback, int min, int max) {
        long parsed = longValue(env, name, fallback, min);
        if (parsed > max) {
            throw new IllegalArgumentException(name + " must be at most " + max + ": " + parsed);
        }
        return (int) parsed;
    }

    private static int lengthValue(Map<String, String> env, String name, int fallback) {
        int parsed = intValue(env, name, fallback, MIN_LENGTH, MAX_LENGTH);
        if (Integer.bitCount(parsed) != 1) {
            throw new IllegalArgumentException(name + " must be a power of two: " + parsed);
        }
        return parsed;
    }

    private static EngineIdle engineIdleValue(Map<String, String> env, String name, EngineIdle fallback) {
        String value = raw(env, name);
        if (value == null) return fallback;
        String wanted = value.toLowerCase(Locale.ROOT);
        for (EngineIdle idle : EngineIdle.values()) {
            if (idle.value().equals(wanted)) return idle;
        }
        throw new IllegalArgumentException(name + " must be backoff, sleeping, yielding or busy-spin: " + value);
    }

    private static ArchiveThreading archiveThreadingValue(Map<String, String> env, String name,
                                                          ArchiveThreading fallback) {
        String value = raw(env, name);
        if (value == null) return fallback;
        String wanted = value.toLowerCase(Locale.ROOT);
        for (ArchiveThreading threading : ArchiveThreading.values()) {
            if (threading.value().equals(wanted)) return threading;
        }
        throw new IllegalArgumentException(name + " must be shared or dedicated: " + value);
    }

    private static RingWait ringWaitValue(Map<String, String> env, String name, RingWait fallback) {
        String value = raw(env, name);
        if (value == null) return fallback;
        String wanted = value.toLowerCase(Locale.ROOT);
        for (RingWait wait : RingWait.values()) {
            if (wait.value().equals(wanted)) return wait;
        }
        throw new IllegalArgumentException(name + " must be blocking, yielding or busy-spin: " + value);
    }

    /**
     * A comma-separated list of IPv4 or IPv6 literals (P16-9), each returned in its canonical form so that two
     * spellings of one address compare equal. Never a host name: nothing here resolves through DNS. Blank means
     * the fallback; {@code none} means an empty list.
     */
    private static List<String> addressListValue(Map<String, String> env, String name, String fallback) {
        String value = stringValue(env, name, fallback);
        List<String> out = new ArrayList<>();
        if (value.equalsIgnoreCase("none")) {
            return List.of();
        }
        for (String part : value.split(",")) {
            String literal = part.trim();
            if (literal.isEmpty()) continue;
            byte[] bytes = literal.indexOf('[') >= 0 || literal.indexOf('%') >= 0 ? null
                    : NetUtil.createByteArrayFromIpAddressString(literal);
            if (bytes == null) {
                throw new IllegalArgumentException(name + " must list IPv4 or IPv6 addresses (no host names, "
                        + "ports or brackets): " + literal);
            }
            String canonical = NetUtil.bytesToIpAddress(bytes);
            if (!out.contains(canonical)) out.add(canonical);
        }
        return List.copyOf(out);
    }

    private static final long MS = 1_000_000L;

    /** The {@code AUTH_*} keys (P24-2), each blank meaning the {@link AuthSettings#defaults()} value. */
    private static AuthSettings authValue(Map<String, String> env) {
        AuthSettings d = AuthSettings.defaults();
        long day = 86_400_000L;
        return new AuthSettings(
                booleanValue(env, AUTH_ENFORCED, d.enforced()),
                originListValue(env, AUTH_ALLOWED_ORIGINS, d.allowedOrigins()),
                msValue(env, AUTH_SESSION_IDLE_MS, d.sessionIdleNanos(), 30 * day),
                msValue(env, AUTH_SESSION_MAX_MS, d.sessionMaxNanos(), 30 * day),
                msValue(env, AUTH_ADMIN_IDLE_MS, d.adminIdleNanos(), day),
                msValue(env, AUTH_ADMIN_MAX_MS, d.adminMaxNanos(), day),
                msValue(env, AUTH_DEMO_IDLE_MS, d.demoIdleNanos(), day),
                msValue(env, AUTH_DEMO_MAX_MS, d.demoMaxNanos(), day),
                intValue(env, AUTH_DEMO_RATE_PER_HOUR, d.demoPerHour(), 1, 3_600),
                msValue(env, AUTH_SETUP_LINK_TTL_MS, d.setupLinkTtlNanos(), 30 * day),
                intValue(env, AUTH_LOGIN_RATE, d.loginPerMinute(), 1, 60_000),
                intValue(env, AUTH_LOGIN_BURST, d.loginBurst(), 1, 10_000),
                intValue(env, AUTH_EMAIL_RATE, d.emailPerMinute(), 1, 60_000),
                intValue(env, AUTH_EMAIL_BURST, d.emailBurst(), 1, 10_000),
                intValue(env, AUTH_PUBLIC_RATE, d.publicPerSecond(), 1, 1_000_000),
                intValue(env, AUTH_PUBLIC_BURST, d.publicBurst(), 1, 1_000_000),
                intValue(env, AUTH_LOCKOUT_FAILURES, d.lockoutFailures(), 1, 1_000),
                msValue(env, AUTH_LOCKOUT_MS, d.lockoutNanos(), day));
    }

    /** Validated whether or not it is used, so a bad value never waits for the day sign-in is enforced. */
    private DemoReset demoValue(Map<String, String> env) {
        long dollars = longValue(env, DEMO_START_CASH, 1_000_000L, 0L);
        if (dollars > 100_000_000L) {
            throw new IllegalArgumentException(DEMO_START_CASH + " must be at most 100000000 (whole dollars): " + dollars);
        }
        int shares = intValue(env, DEMO_START_POSITION, 200, 0, 1_000_000);
        return authSettings.enforced() ? new DemoReset(dollars * Prices.SCALE, sessionSymbol, shares) : null;
    }

    /** A duration key in milliseconds, from 1 ms to {@code maxMs}, returned in nanoseconds. */
    private static long msValue(Map<String, String> env, String name, long fallbackNanos, long maxMs) {
        long ms = longValue(env, name, fallbackNanos / MS, 1L);
        if (ms > maxMs) {
            throw new IllegalArgumentException(name + " must be at most " + maxMs + ": " + ms);
        }
        return ms * MS;
    }

    /**
     * A comma-separated list of exact origins (P24-2): {@code http} or {@code https}, a host, an optional port, and
     * nothing after it (no path, no trailing slash), as a browser sends in {@code Origin}. Returned lower-cased.
     */
    private static List<String> originListValue(Map<String, String> env, String name, List<String> fallback) {
        String value = raw(env, name);
        if (value == null) return fallback;
        List<String> out = new ArrayList<>();
        for (String part : value.split(",")) {
            String origin = part.trim().toLowerCase(Locale.ROOT);
            if (origin.isEmpty()) continue;
            if (!ORIGIN.matcher(origin).matches()) {
                throw new IllegalArgumentException(name + " must list origins such as https://example.com "
                        + "(a scheme, a host, an optional port, no path): " + origin);
            }
            if (!out.contains(origin)) out.add(origin);
        }
        if (out.isEmpty()) throw new IllegalArgumentException(name + " lists no origin");
        return List.copyOf(out);
    }

    private static final Pattern ORIGIN =
            Pattern.compile("^https?://[a-z0-9.\\-]+(:[0-9]{1,5})?$");

    private static boolean booleanValue(Map<String, String> env, String name, boolean fallback) {
        String value = raw(env, name);
        if (value == null) return fallback;
        if (value.equalsIgnoreCase("true"))  return true;
        if (value.equalsIgnoreCase("false")) return false;
        throw new IllegalArgumentException(name + " must be true or false: " + value);
    }
}
