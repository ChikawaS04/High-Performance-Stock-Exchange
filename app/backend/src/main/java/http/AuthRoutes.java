package http;

import auth.AuthCounters;
import auth.AuthLimiter;
import auth.AuthService;
import auth.AuthSettings;
import auth.PasswordHasher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import config.ExchangeConfig;
import db.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import util.AuthStatus;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The {@code /auth} routes (P24-2, D4, D6, D17). Checks run on the event loop with no database, in this order:
 * an unknown path is 404; a wrong method 405 with {@code Allow}; a body over 4 KiB 413; a POST whose {@code Origin}
 * is missing or not allowed, or whose {@code Content-Type} is not {@code application/json}, 403 (the CSRF defence);
 * then the rate limits (429 with {@code Retry-After}); then the body (400). A request that passes runs on its own
 * executor ({@value #THREADS} threads, at most {@value #MAX_PENDING} pending, 503 BUSY beyond), on read-write
 * connections at READ COMMITTED with a statement timeout.
 *
 * <table>
 *   <caption>Routes</caption>
 *   <tr><td>GET {@code /auth/session}</td><td>200 the session's owner, or 401 (and the cookie cleared)</td></tr>
 *   <tr><td>POST {@code /auth/login}</td><td>{@code {email, password}}: 200 and the session cookie, or 401</td></tr>
 *   <tr><td>POST {@code /auth/logout}</td><td>204, the session deleted and the cookie cleared</td></tr>
 *   <tr><td>POST {@code /auth/demo}</td><td>200 and a demo session cookie</td></tr>
 *   <tr><td>POST {@code /auth/setup}</td><td>{@code {token, password}}: a trader's password, or an admin's first step</td></tr>
 *   <tr><td>GET {@code /auth/admin/session}</td><td>200 the admin, or 401</td></tr>
 *   <tr><td>POST {@code /auth/admin/login}</td><td>{@code {email, password, code}}: 200 and the admin cookie, or 401</td></tr>
 *   <tr><td>POST {@code /auth/admin/totp}</td><td>{@code {token, code}}: completes admin enrolment</td></tr>
 *   <tr><td>POST {@code /auth/admin/logout}</td><td>204</td></tr>
 * </table>
 *
 * Cookies are {@code __Host-} prefixed, {@code Path=/; Secure; HttpOnly; SameSite=Strict}, with {@code Max-Age} the
 * session's absolute lifetime. Expired sessions are also swept at most once an hour, on this executor, after a
 * request. Never logs a body, a cookie or a token.
 */
public final class AuthRoutes implements AuthHandler {

    private static final Logger log = LoggerFactory.getLogger(AuthRoutes.class);

    public static final String SESSION = "/auth/session";
    public static final String LOGIN = "/auth/login";
    public static final String LOGOUT = "/auth/logout";
    public static final String DEMO = "/auth/demo";
    public static final String SETUP = "/auth/setup";
    public static final String ADMIN_SESSION = "/auth/admin/session";
    public static final String ADMIN_LOGIN = "/auth/admin/login";
    public static final String ADMIN_TOTP = "/auth/admin/totp";
    public static final String ADMIN_LOGOUT = "/auth/admin/logout";

    public static final String SESSION_COOKIE = "__Host-credo_session";
    public static final String ADMIN_COOKIE = "__Host-credo_admin";

    private static final Set<String> GETS = Set.of(SESSION, ADMIN_SESSION);
    private static final Set<String> POSTS = Set.of(LOGIN, LOGOUT, DEMO, SETUP, ADMIN_LOGIN, ADMIN_TOTP, ADMIN_LOGOUT);

    static final int THREADS = 2;
    static final int MAX_PENDING = 16;
    static final int STATEMENT_TIMEOUT_MS = 5_000;
    private static final long CLOSE_TIMEOUT_MS = 5_000L;
    static final long SWEEP_INTERVAL_NANOS = 3_600_000_000_000L;
    private static final int MAX_FIELD_CHARS = 512;

    private static final AuthResponse INVALID_CREDENTIALS = AuthResponse.error(401, "INVALID_CREDENTIALS");
    private static final AuthResponse INVALID_LINK = AuthResponse.error(400, "INVALID_LINK");
    private static final AuthResponse WEAK_PASSWORD = AuthResponse.error(400, "WEAK_PASSWORD");
    private static final AuthResponse INVALID_CODE = AuthResponse.error(401, "INVALID_CODE");
    private static final AuthResponse DEMO_UNAVAILABLE = AuthResponse.error(503, "DEMO_UNAVAILABLE");

    /** One executor thread's connection. */
    private static final class Worker {
        Connection connection;
    }

    /** One route's database work. */
    private interface Task {
        AuthResponse run(Connection c) throws SQLException;
    }

    private final AuthService service;
    private final AuthLimiter limiter;
    private final AuthCounters counters;
    private final ApiService.ConnectionSource connections;
    private final List<String> allowedOrigins;
    private final ApiExecutor<Worker> executor;
    private final ObjectMapper mapper = new ObjectMapper();
    private final LongSupplier monotonic;
    private final AtomicLong lastSweep;

    /**
     * @param monotonic a nanosecond clock for the sweep interval ({@link System#nanoTime()} in production)
     */
    AuthRoutes(AuthService service, AuthLimiter limiter, ApiService.ConnectionSource connections, int threads,
               int maxPending, LongSupplier monotonic) {
        this.service = service;
        this.limiter = limiter;
        this.counters = service.counters();
        this.connections = connections;
        this.allowedOrigins = lower(service.settings().allowedOrigins());
        this.monotonic = monotonic;
        this.lastSweep = new AtomicLong(monotonic.getAsLong());
        this.executor = new ApiExecutor<>("auth", threads, maxPending, Worker::new, AuthRoutes::closeWorker,
                CLOSE_TIMEOUT_MS);
    }

    public AuthRoutes(AuthService service, AuthLimiter limiter, ApiService.ConnectionSource connections) {
        this(service, limiter, connections, THREADS, MAX_PENDING, System::nanoTime);
    }

    /** The routes for the database {@code DB_URL} names, on the configured settings, with production Argon2id. */
    public static AuthRoutes forVenue(ExchangeConfig config) {
        AuthSettings settings = config.authSettings();
        Database database = new Database(config.dbUrl(), config.dbUser(), config.dbPassword(), Database.Timing.API);
        AuthService service = new AuthService(settings, new PasswordHasher(), AuthService::wallNanos,
                new AuthCounters(settings.enforced()));
        return new AuthRoutes(service, new AuthLimiter(settings), database::connect);
    }

    private static List<String> lower(List<String> origins) {
        List<String> out = new ArrayList<>(origins.size());
        for (String o : origins) out.add(o.toLowerCase(Locale.ROOT));
        return List.copyOf(out);
    }

    @Override
    public AuthStatus status() {
        return counters;
    }

    @Override
    public AuthResponse handle(AuthRequest req, Consumer<AuthResponse> done) {
        String path = req.path();
        boolean get = GETS.contains(path);
        if (!get && !POSTS.contains(path)) return AuthResponse.NOT_FOUND;
        String allowed = get ? "GET" : "POST";
        if (!allowed.equals(req.method())) return AuthResponse.methodNotAllowed(allowed);
        if (req.body() == null) return AuthResponse.TOO_LARGE;
        if (!get && (!originAllowed(req.origin()) || !isJson(req.contentType()))) return AuthResponse.FORBIDDEN;

        int wait = limiter.admitPublic();
        if (wait == 0) wait = switch (path) {
            case LOGIN, ADMIN_LOGIN, SETUP, ADMIN_TOTP -> limiter.admitAddress(req.clientKey());
            case DEMO -> limiter.admitDemo(req.clientKey());
            default -> 0;
        };
        if (wait > 0) {
            counters.noteRateLimited();
            return AuthResponse.rateLimited(wait);
        }

        JsonNode body = get ? null : parse(req.body());
        if (!get && body == null) return AuthResponse.BAD_REQUEST;
        String sessionCookie = cookie(req.cookies(), SESSION_COOKIE);
        String adminCookie = cookie(req.cookies(), ADMIN_COOKIE);
        String key = req.clientKey();

        Task task;
        switch (path) {
            case SESSION -> task = c -> {
                AuthService.TraderSession s = service.session(c, sessionCookie);
                if (s == null) return unauthenticated(sessionCookie, SESSION_COOKIE);
                return ok(traderBody(s), List.of());
            };
            case ADMIN_SESSION -> task = c -> {
                AuthService.AdminSession s = service.adminSession(c, adminCookie);
                if (s == null) return unauthenticated(adminCookie, ADMIN_COOKIE);
                return ok(adminBody(s), List.of());
            };
            case LOGIN -> {
                String email = text(body, "email");
                String password = text(body, "password");
                if (email == null || password == null) return AuthResponse.BAD_REQUEST;
                int emailWait = limiter.admitEmail(email, false);
                if (emailWait > 0) {
                    counters.noteRateLimited();
                    return AuthResponse.rateLimited(emailWait);
                }
                task = c -> {
                    AuthService.Issued<AuthService.TraderSession> s = service.login(c, email, password, sessionCookie, key);
                    if (s == null) return INVALID_CREDENTIALS;
                    return ok(traderBody(s.owner()), List.of(setCookie(SESSION_COOKIE, s.token(), s.maxAgeSeconds())));
                };
            }
            case DEMO -> task = c -> {
                AuthService.Issued<AuthService.TraderSession> s = service.demo(c, sessionCookie, key);
                if (s == null) return DEMO_UNAVAILABLE;
                return ok(traderBody(s.owner()), List.of(setCookie(SESSION_COOKIE, s.token(), s.maxAgeSeconds())));
            };
            case LOGOUT -> task = c -> {
                service.logout(c, sessionCookie);
                return noContent(SESSION_COOKIE);
            };
            case ADMIN_LOGOUT -> task = c -> {
                service.adminLogout(c, adminCookie);
                return noContent(ADMIN_COOKIE);
            };
            case SETUP -> {
                String token = text(body, "token");
                String password = text(body, "password");
                if (token == null || password == null) return AuthResponse.BAD_REQUEST;
                task = c -> {
                    AuthService.SetupResult r = service.setup(c, token, password);
                    return switch (r.outcome()) {
                        case PASSWORD_SET -> ok(mapper.createObjectNode().put("result", "PASSWORD_SET"), List.of());
                        case TOTP_REQUIRED -> ok(mapper.createObjectNode().put("result", "TOTP_REQUIRED")
                                .put("otpauthUri", r.otpauthUri()).put("secret", r.secret()), List.of());
                        case WEAK_PASSWORD -> WEAK_PASSWORD;
                        case INVALID_LINK -> INVALID_LINK;
                    };
                };
            }
            case ADMIN_TOTP -> {
                String token = text(body, "token");
                String code = text(body, "code");
                if (token == null || code == null) return AuthResponse.BAD_REQUEST;
                task = c -> switch (service.enrolTotp(c, token, code, key)) {
                    case ENROLLED -> ok(mapper.createObjectNode().put("result", "ENROLLED"), List.of());
                    case INVALID_LINK -> INVALID_LINK;
                    case INVALID_CODE -> INVALID_CODE;
                };
            }
            case ADMIN_LOGIN -> {
                String email = text(body, "email");
                String password = text(body, "password");
                String code = text(body, "code");
                if (email == null || password == null || code == null) return AuthResponse.BAD_REQUEST;
                int emailWait = limiter.admitEmail(email, true);
                if (emailWait > 0) {
                    counters.noteRateLimited();
                    return AuthResponse.rateLimited(emailWait);
                }
                task = c -> {
                    AuthService.Issued<AuthService.AdminSession> s =
                            service.adminLogin(c, email, password, code, adminCookie, key);
                    if (s == null) return INVALID_CREDENTIALS;
                    return ok(adminBody(s.owner()), List.of(setCookie(ADMIN_COOKIE, s.token(), s.maxAgeSeconds())));
                };
            }
            default -> throw new IllegalStateException("unrouted " + path);
        }

        boolean queued = executor.submit(worker -> {
            AuthResponse response;
            try {
                response = execute(worker, task);
            } catch (RuntimeException e) {
                log.warn("An /auth request failed: {}", e.toString());
                closeWorker(worker);
                response = AuthResponse.INTERNAL;
            }
            done.accept(response);   // every request accepted here gets exactly one answer
            maybeSweep(worker);
        });
        if (!queued) {
            counters.noteBusy();
            return AuthResponse.BUSY;
        }
        return null;
    }

    // ------------------------------------------------------------------ checks

    private boolean originAllowed(String origin) {
        return origin != null && allowedOrigins.contains(origin.trim().toLowerCase(Locale.ROOT));
    }

    private static boolean isJson(String contentType) {
        if (contentType == null) return false;
        int semi = contentType.indexOf(';');
        String media = (semi < 0 ? contentType : contentType.substring(0, semi)).trim();
        return "application/json".equalsIgnoreCase(media);
    }

    /** The body as a JSON object; an empty body is an empty object. Null for anything else. */
    private JsonNode parse(byte[] body) {
        if (body.length == 0) return mapper.createObjectNode();
        try {
            JsonNode n = mapper.readTree(body);
            return n != null && n.isObject() ? n : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** A string field of at most {@value #MAX_FIELD_CHARS} characters, or null. */
    private static String text(JsonNode body, String field) {
        JsonNode n = body.get(field);
        if (n == null || !n.isTextual()) return null;
        String s = n.textValue();
        return s.isEmpty() || s.length() > MAX_FIELD_CHARS ? null : s;
    }

    /** The first value of cookie {@code name} across the {@code Cookie} headers, or null. */
    static String cookie(List<String> headers, String name) {
        for (String header : headers) {
            if (header == null) continue;
            for (String part : header.split(";")) {
                String p = part.trim();
                int eq = p.indexOf('=');
                if (eq > 0 && p.substring(0, eq).trim().equals(name)) {
                    String v = p.substring(eq + 1).trim();
                    return v.isEmpty() ? null : v;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ answers

    static String setCookie(String name, String token, long maxAgeSeconds) {
        return name + "=" + token + "; Path=/; Max-Age=" + maxAgeSeconds + "; Secure; HttpOnly; SameSite=Strict";
    }

    static String clearCookie(String name) {
        return name + "=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Strict";
    }

    private static AuthResponse unauthenticated(String presented, String cookie) {
        return AuthResponse.error(401, "UNAUTHENTICATED", presented == null ? List.of() : List.of(clearCookie(cookie)));
    }

    private static AuthResponse noContent(String cookie) {
        return new AuthResponse(204, new byte[0], 0, List.of(clearCookie(cookie)), null);
    }

    private AuthResponse ok(ObjectNode body, List<String> cookies) {
        try {
            return new AuthResponse(200, mapper.writeValueAsBytes(body), 0, cookies, null);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot serialize an /auth body", e);
        }
    }

    private ObjectNode traderBody(AuthService.TraderSession s) {
        ObjectNode body = mapper.createObjectNode();
        body.put("kind", s.kind());
        body.putObject("participant").put("id", s.participantId()).put("name", s.participantName())
                .put("kind", s.participantKind()).put("demo", s.demo());
        body.putObject("trader").put("id", s.traderId()).put("displayName", s.displayName()).put("role", s.role());
        return body;
    }

    private ObjectNode adminBody(AuthService.AdminSession s) {
        ObjectNode body = mapper.createObjectNode();
        body.putObject("admin").put("id", s.adminId()).put("displayName", s.displayName()).put("email", s.email());
        return body;
    }

    // ------------------------------------------------------------------ the executor side

    private AuthResponse execute(Worker worker, Task task) {
        boolean fresh = worker.connection == null;   // a connection opened for this request is never retried
        try {
            if (fresh) worker.connection = open();
            return task.run(worker.connection);
        } catch (SQLException e) {
            if (!Database.isUnavailable(e)) return failed(worker, e);
            closeWorker(worker);
            if (fresh) return unavailable(e);
            try {
                worker.connection = open();
                return task.run(worker.connection);
            } catch (SQLException again) {
                if (!Database.isUnavailable(again)) return failed(worker, again);
                closeWorker(worker);
                return unavailable(again);
            }
        }
    }

    private AuthResponse failed(Worker worker, SQLException e) {
        log.warn("An /auth request failed (SQLState {}): {}", e.getSQLState(), e.getMessage());
        closeWorker(worker);
        return "57014".equals(e.getSQLState()) ? AuthResponse.DATABASE_UNAVAILABLE : AuthResponse.INTERNAL;
    }

    private static AuthResponse unavailable(SQLException e) {
        log.warn("/auth answers 503: the database cannot be reached: {}", e.toString());
        return AuthResponse.DATABASE_UNAVAILABLE;
    }

    private void maybeSweep(Worker worker) {
        long now = monotonic.getAsLong();
        long last = lastSweep.get();
        if (now - last < SWEEP_INTERVAL_NANOS || !lastSweep.compareAndSet(last, now)) return;
        try {
            if (worker.connection == null) worker.connection = open();
            int n = service.sweep(worker.connection);
            if (n > 0) log.info("Swept {} expired sessions", n);
        } catch (SQLException | RuntimeException e) {
            log.warn("The session sweep failed: {}", e.toString());
            closeWorker(worker);
        }
    }

    private Connection open() throws SQLException {
        Connection c = connections.connect();
        try {
            try (Statement s = c.createStatement()) {
                s.execute("SET statement_timeout = " + STATEMENT_TIMEOUT_MS);
            }
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            return c;
        } catch (SQLException e) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // already failing
            }
            throw e;
        }
    }

    private static void closeWorker(Worker worker) {
        Connection c = worker.connection;
        worker.connection = null;
        if (c == null) return;
        try {
            c.close();
        } catch (SQLException ignored) {
            // nothing to recover
        }
    }

    /** Tasks queued or running now; for tests. */
    int pending() {
        return executor.pending();
    }

    /** For tests: the routes as a map of path to method. */
    static Map<String, String> routes() {
        Map<String, String> m = new java.util.TreeMap<>();
        for (String p : GETS) m.put(p, "GET");
        for (String p : POSTS) m.put(p, "POST");
        return m;
    }

    @Override
    public void close() {
        executor.close();
    }
}
