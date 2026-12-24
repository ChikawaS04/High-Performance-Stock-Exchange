package http;

import admin.Actor;
import admin.AdminReads;
import admin.AdminService;
import admin.Audit;
import admin.Body;
import admin.FirmService;
import admin.Funding;
import admin.LimitRules;
import admin.Refused;
import admin.Tx;
import auth.AuthLimiter;
import auth.AuthService;
import auth.Tokens;
import clearing.DemoReset;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import db.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import risk.RiskDesk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The venue admin API, {@code /api/admin}, and the firm API, {@code /api/firm} (P24-7a, D2, D15). {@link #ROUTES} is
 * the whole of both.
 *
 * <p><b>Who may call.</b> Every route is in the table with its {@link Guard}, and a request reaches a route's code
 * only through {@link #actor}, so none can exist without one. {@code ADMIN} needs a live session named by the admin
 * cookie, and such a session is only made by a sign-in with a correct TOTP code. {@code FIRM} needs a live trader
 * session of a FIRM_ADMIN of a firm. Neither looks at {@code AUTH_ENFORCED}, at an API key, or at the house identity
 * that unauthenticated requests elsewhere act for: with enforcement off these routes are just as closed.
 *
 * <p><b>Checks on the event loop</b>, with no database, in this order: 404, 405 with {@code Allow}, 413, 403 for a
 * POST whose {@code Origin} or {@code Content-Type} is not allowed (the CSRF defence), 429 per address, 401 with no
 * cookie. Then the route's lane: the session (401, 403), 429 per login for a POST, the parameters or body (400), and
 * the action. So nobody without a session learns what a route takes.
 *
 * <p><b>Lanes.</b> {@code admin} and {@code firm}: one thread, one connection and {@value #MAX_PENDING} pending
 * requests each, 503 BUSY beyond, so neither holds up the other, {@code /auth} or a WebSocket upgrade. A connection
 * is opened by a lane's first request ({@link ManagementLane}).
 *
 * <p><b>Transactions.</b> The session is looked up in one of its own. A read then runs in a read-only snapshot; an
 * action runs READ COMMITTED with its audit row, and commits once. A refused one rolls back, and gets its audit row
 * alone ({@link Audit}). A wait past the lock or statement timeout, or a deadlock, is 503 BUSY with nothing written.
 * A commit whose answer was lost is 503 OUTCOME_UNKNOWN: it may have happened, and is never repeated here.
 *
 * <p><b>The risk stage</b> (P24-7a-2) is asked through {@link RiskDesk}, at most 2 s: 503 BUSY or STAGE_TIMEOUT when
 * it does not answer. What an action owes it after its transaction, whichever way that ended, is its
 * {@link Tx.Outcome}. A suspension that answers STAGE_TIMEOUT stands, and its orders are cancelled when the stage
 * comes to it.
 *
 * <p><b>After a commit</b> the open channels are rechecked ({@link #onSessionsChanged}) and the risk loader reads
 * again ({@link #onRiskChanged}); both only ask, and return at once.
 *
 * <p>Logs name logins, routes and ids; never a body, an email, a name, a link or a key.
 */
public final class ManagementRoutes implements ManagementHandler {

    private static final Logger log = LoggerFactory.getLogger(ManagementRoutes.class);

    static final String ADMIN_PATH = "/api/admin";
    static final String FIRM_PATH = "/api/firm";

    static final int THREADS = 1;
    static final int MAX_PENDING = 16;
    private static final long CLOSE_TIMEOUT_MS = 5_000L;
    private static final long NO_ID = Long.MAX_VALUE;

    private static final AuthResponse UNAUTHENTICATED = AuthResponse.error(401, "UNAUTHENTICATED");
    private static final AuthResponse OUTCOME_UNKNOWN = new AuthResponse(503,
            "{\"error\":\"OUTCOME_UNKNOWN\"}".getBytes(StandardCharsets.UTF_8), 0, List.of(), null);

    enum Guard { ADMIN, FIRM }

    /** What an action changed that something running must hear about. */
    private enum Effect { NONE, SESSIONS, RISK, BOTH }

    /** One request as a route sees it, after its guard has passed. */
    private record Input(List<String> ids, ApiParams params, JsonNode body) {

        long id() {
            return Long.parseLong(ids.get(0));
        }

        Body body(String... fields) {
            return new Body(body, Set.of(fields));
        }
    }

    private record Result(int status, ObjectNode body) {
    }

    private interface Read {
        ObjectNode run(ManagementRoutes m, Connection c, Actor actor, Input in) throws SQLException;
    }

    private interface Action {
        Result run(ManagementRoutes m, Tx tx, Input in) throws SQLException;
    }

    /**
     * One route.
     *
     * @param path       segments after the guard's prefix; {@code #} is a numeric id and {@code $} a key id
     * @param name       the action, as an audit row of a refused attempt names it
     * @param targetType what the path's id names, for that row; null when it has none
     * @param params     the query parameters a GET takes
     */
    record Route(Guard guard, String method, String path, String name, String targetType, Set<String> params, Read read,
                 Action action, Effect effect) {

        String[] segments() {
            return path.isEmpty() ? new String[0] : path.split("/");
        }

        String full() {
            return (guard == Guard.ADMIN ? ADMIN_PATH : FIRM_PATH) + (path.isEmpty() ? "" : "/" + path);
        }
    }

    private static Route get(Guard guard, String path, String name, String target, Set<String> params, Read read) {
        return new Route(guard, "GET", path, name, target, params, read, null, Effect.NONE);
    }

    private static Route post(Guard guard, String path, String name, String target, Effect effect, Action action) {
        return new Route(guard, "POST", path, name, target, Set.of(), null, action, effect);
    }

    private static Result ok(ObjectNode body) {
        return new Result(200, body);
    }

    private static Result created(ObjectNode body) {
        return new Result(201, body);
    }

    private static final Set<String> KINDS = Set.of("FIRM", "INDIVIDUAL");
    private static final Set<String> ROLES = Set.of("TRADER", "VIEWER", "FIRM_ADMIN");
    private static final Set<String> FIRM_ADDS = Set.of("TRADER", "VIEWER");
    private static final Set<String> REQUEST_STATUSES = Set.of("PENDING", "APPROVED", "REJECTED", "EXPIRED");
    private static final Set<String> STATUSES = Set.of("PENDING", "ACTIVE", "SUSPENDED", "CLOSED");
    private static final Pattern ACTION = Pattern.compile("[A-Z][A-Z0-9_]{1,63}");
    private static final Set<String> LIMIT_FIELDS = Set.of(LimitRules.FIELDS);
    static final int MAX_NAME = 100;
    static final int MAX_REASON = 500;

    static final List<Route> ROUTES = List.of(
            // --- requests
            get(Guard.ADMIN, "requests", "REQUESTS_READ", null, Set.of("status", "before", "limit"), (m, c, a, in) ->
                    AdminReads.requests(c, in.params.oneOf("status", REQUEST_STATUSES), before(in), in.params.limit(), m.now())),
            get(Guard.ADMIN, "requests/#", "REQUEST_READ", "access_request", Set.of(), (m, c, a, in) ->
                    AdminReads.request(c, in.id(), m.now())),
            post(Guard.ADMIN, "requests/#/approve", "REQUEST_APPROVED", "access_request", Effect.RISK, (m, tx, in) -> {
                Body b = in.body("name", "limits", "deposit");
                Body deposit = b.optionalObject("deposit", Funding.FIRST_DEPOSIT_FIELDS);
                return ok(m.admins.approve(tx, in.id(), b.optionalText("name", MAX_NAME), limits(b),
                        deposit == null ? null : Funding.Deposit.read(deposit, false)));
            }),
            post(Guard.ADMIN, "requests/#/reject", "REQUEST_REJECTED", "access_request", Effect.NONE, (m, tx, in) ->
                    ok(m.admins.reject(tx, in.id(), in.body("reason").text("reason", MAX_REASON)))),
            // --- participants and traders
            get(Guard.ADMIN, "participants", "PARTICIPANTS_READ", null, Set.of("status", "after", "limit"), (m, c, a, in) ->
                    AdminReads.participants(c, in.params.oneOf("status", STATUSES),
                            in.params.longValue("after", 0L, 0L, Long.MAX_VALUE), in.params.limit())),
            post(Guard.ADMIN, "participants", "PARTICIPANT_CREATED", null, Effect.RISK, (m, tx, in) -> {
                Body b = in.body("name", "kind", "trader", "limits");
                String name = b.text("name", MAX_NAME);
                String kind = b.oneOf("kind", KINDS);
                Body t = b.optionalObject("trader", Set.of("displayName", "email", "role"));
                if (t == null) throw Refused.badRequest("trader");
                return created(m.admins.createParticipant(tx, name, kind, new AdminService.FirstTrader(
                        t.text("displayName", MAX_NAME), t.optionalEmail("email"), t.oneOf("role", ROLES)), limits(b)));
            }),
            get(Guard.ADMIN, "participants/#", "PARTICIPANT_READ", "participant", Set.of(), (m, c, a, in) ->
                    m.admins.withLive(AdminReads.participant(c, in.id(), m.now()))),
            post(Guard.ADMIN, "participants/#/suspend", "PARTICIPANT_SUSPENDED", "participant", Effect.BOTH, (m, tx, in) ->
                    ok(m.admins.suspend(tx, in.id(), in.body("reason").oneOf("reason", AdminService.REASONS)))),
            post(Guard.ADMIN, "participants/#/reactivate", "PARTICIPANT_REACTIVATED", "participant", Effect.RISK,
                    (m, tx, in) -> {
                        in.body();
                        return ok(m.admins.reactivate(tx, in.id()));
                    }),
            post(Guard.ADMIN, "participants/#/close", "PARTICIPANT_CLOSED", "participant", Effect.BOTH, (m, tx, in) ->
                    ok(m.admins.close(tx, in.id(), in.body("reason").oneOf("reason", AdminService.REASONS)))),
            post(Guard.ADMIN, "demo/reset", "DEMO_RESET", null, Effect.RISK, (m, tx, in) ->
                    ok(m.admins.resetDemo(tx, in.body("requestId").uuid("requestId")))),
            post(Guard.ADMIN, "participants/#/traders", "TRADER_ADDED", "participant", Effect.NONE, (m, tx, in) -> {
                Body b = in.body("displayName", "email", "role", "tradingAllowed");
                Boolean trading = b.optionalBool("tradingAllowed");
                return created(m.admins.addTrader(tx, in.id(), b.text("displayName", MAX_NAME), b.optionalEmail("email"),
                        b.oneOf("role", ROLES), trading == null || trading));
            }),
            post(Guard.ADMIN, "traders/#/role", "TRADER_ROLE_CHANGED", "trader", Effect.SESSIONS, (m, tx, in) ->
                    ok(m.admins.role(tx, in.id(), in.body("role").oneOf("role", ROLES)))),
            post(Guard.ADMIN, "traders/#/trading-right", "TRADER_TRADING_RIGHT_CHANGED", "trader", Effect.SESSIONS,
                    (m, tx, in) -> ok(m.admins.tradingRight(tx, in.id(), in.body("allowed").bool("allowed")))),
            post(Guard.ADMIN, "traders/#/disable", "TRADER_DISABLED", "trader", Effect.BOTH, (m, tx, in) -> {
                in.body();
                return ok(m.admins.disable(tx, in.id()));
            }),
            post(Guard.ADMIN, "traders/#/enable", "TRADER_ENABLED", "trader", Effect.BOTH, (m, tx, in) -> {
                in.body();
                return ok(m.admins.enable(tx, in.id()));
            }),
            post(Guard.ADMIN, "traders/#/setup-link", "SETUP_LINK_ISSUED", "trader", Effect.SESSIONS, (m, tx, in) -> {
                in.body();
                return ok(m.admins.setupLink(tx, in.id()));
            }),
            post(Guard.ADMIN, "traders/#/sign-out", "TRADER_SIGNED_OUT", "trader", Effect.SESSIONS, (m, tx, in) -> {
                in.body();
                return ok(m.admins.signOut(tx, in.id()));
            }),
            // --- API keys
            get(Guard.ADMIN, "participants/#/keys", "API_KEYS_READ", "participant", Set.of(), (m, c, a, in) ->
                    AdminReads.keys(c, in.id(), m.now())),
            post(Guard.ADMIN, "participants/#/keys", "API_KEY_ISSUED", "participant", Effect.NONE, (m, tx, in) -> {
                Body b = in.body("traderId", "label", "trade", "read", "expiresTs");
                Long expires = b.optionalLong("expiresTs");
                if (expires != null && expires <= 0L) throw Refused.outOfBounds("expiresTs");
                return created(m.admins.issueKey(tx, in.id(), b.number("traderId", 1L, Long.MAX_VALUE),
                        b.text("label", MAX_NAME), b.bool("trade"), b.bool("read"), expires == null ? 0L : expires));
            }),
            post(Guard.ADMIN, "keys/$/revoke", "API_KEY_REVOKED", "api_key", Effect.SESSIONS, (m, tx, in) -> {
                in.body();
                return ok(m.admins.revokeKey(tx, in.ids.get(0)));
            }),
            // --- limits, ledger, statements
            get(Guard.ADMIN, "limits/default", "DEFAULT_LIMITS_READ", null, Set.of(), (m, c, a, in) ->
                    AdminReads.defaultLimits(c)),
            post(Guard.ADMIN, "limits/default", "DEFAULT_LIMITS_CHANGED", null, Effect.RISK, (m, tx, in) ->
                    ok(m.admins.setDefaultLimits(tx, new Body(in.body, LIMIT_FIELDS).limits()))),
            post(Guard.ADMIN, "participants/#/limits", "LIMITS_CHANGED", "participant", Effect.RISK, (m, tx, in) ->
                    ok(m.admins.setLimits(tx, in.id(), new Body(in.body, LIMIT_FIELDS).limits()))),
            get(Guard.ADMIN, "participants/#/ledger", "LEDGER_READ", "participant", Set.of("before", "limit"),
                    (m, c, a, in) -> AdminReads.ledger(c, in.id(), before(in), in.params.limit())),
            post(Guard.ADMIN, "participants/#/ledger", "LEDGER_DEPOSIT", "participant", Effect.RISK, (m, tx, in) -> {
                Funding.Entry e = m.admins.deposit(tx, in.id(),
                        Funding.Deposit.read(new Body(in.body, Funding.FIELDS), true));
                return new Result(e.repeated() ? 200 : 201, e.json().put("repeated", e.repeated()));
            }),
            get(Guard.ADMIN, "participants/#/statement", "STATEMENT_READ", "participant",
                    Set.of("date", "afterSeq", "limit"), (m, c, a, in) -> m.statement(c, in.id(), in)),
            get(Guard.ADMIN, "audit", "AUDIT_READ", null, Set.of("participantId", "action", "before", "limit"),
                    (m, c, a, in) -> AdminReads.audit(c, in.params.longValue("participantId", 0L, 1L, Long.MAX_VALUE),
                            in.params.matching("action", ACTION), before(in), in.params.limit())),

            // --- the caller's own firm
            get(Guard.FIRM, "", "FIRM_READ", null, Set.of(), (m, c, a, in) ->
                    m.admins.withLive(AdminReads.participant(c, a.participantId(), m.now()).without(List.of("traders")))),
            get(Guard.FIRM, "traders", "TRADERS_READ", null, Set.of(), (m, c, a, in) ->
                    AdminReads.traders(c, a.participantId(), m.now())),
            post(Guard.FIRM, "traders", "TRADER_ADDED", null, Effect.NONE, (m, tx, in) -> {
                Body b = in.body("displayName", "email", "role");
                return created(m.firms.addTrader(tx, b.text("displayName", MAX_NAME), b.email("email"),
                        b.oneOf("role", FIRM_ADDS)));
            }),
            post(Guard.FIRM, "traders/#/role", "TRADER_ROLE_CHANGED", "trader", Effect.SESSIONS, (m, tx, in) ->
                    ok(m.firms.role(tx, in.id(), in.body("role").oneOf("role", ROLES)))),
            post(Guard.FIRM, "traders/#/disable", "TRADER_DISABLED", "trader", Effect.BOTH, (m, tx, in) -> {
                in.body();
                return ok(m.firms.disable(tx, in.id()));
            }),
            post(Guard.FIRM, "traders/#/enable", "TRADER_ENABLED", "trader", Effect.BOTH, (m, tx, in) -> {
                in.body();
                return ok(m.firms.enable(tx, in.id()));
            }),
            post(Guard.FIRM, "traders/#/setup-link", "SETUP_LINK_ISSUED", "trader", Effect.SESSIONS, (m, tx, in) -> {
                in.body();
                return ok(m.firms.setupLink(tx, in.id()));
            }),
            post(Guard.FIRM, "traders/#/sign-out", "TRADER_SIGNED_OUT", "trader", Effect.SESSIONS, (m, tx, in) -> {
                in.body();
                return ok(m.firms.signOut(tx, in.id()));
            }),
            get(Guard.FIRM, "keys", "API_KEYS_READ", null, Set.of(), (m, c, a, in) ->
                    AdminReads.keys(c, a.participantId(), m.now())),
            post(Guard.FIRM, "keys/$/revoke", "API_KEY_REVOKED", "api_key", Effect.SESSIONS, (m, tx, in) -> {
                in.body();
                return ok(m.firms.revokeKey(tx, in.ids.get(0)));
            }),
            get(Guard.FIRM, "orders/open", "OPEN_ORDERS_READ", null, Set.of(), (m, c, a, in) ->
                    ReportStore.openOrders(c, m.mapper, a.participantId(), ApiService.MAX_OPEN_ORDERS)),
            get(Guard.FIRM, "statement", "STATEMENT_READ", null, Set.of("date", "afterSeq", "limit"), (m, c, a, in) ->
                    m.statement(c, a.participantId(), in)),
            get(Guard.FIRM, "ledger", "LEDGER_READ", null, Set.of("before", "limit"), (m, c, a, in) ->
                    AdminReads.ledger(c, a.participantId(), before(in), in.params.limit())),
            get(Guard.FIRM, "audit", "AUDIT_READ", null, Set.of("before", "limit"), (m, c, a, in) ->
                    AdminReads.firmAudit(c, a.participantId(), before(in), in.params.limit())));

    private final AuthService auth;
    private final AuthLimiter limiter;
    private final AllowedOrigins origins;
    private final AdminService admins;
    private final FirmService firms;
    private final Audit.RefusedCap cap;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ApiExecutor<ManagementLane> adminLane;
    private final ApiExecutor<ManagementLane> firmLane;
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong refusedNotAudited = new AtomicLong();
    private final AtomicLong rateLimited = new AtomicLong();
    private final AtomicLong busy = new AtomicLong();
    private volatile Runnable sessionsChanged;
    private volatile Runnable riskChanged;

    /**
     * @param sessionWord {@link util.VenueStatus#session()}, for the business date of a deposit
     * @param monotonic   a nanosecond clock for the refused-audit cap ({@link System#nanoTime()} in production)
     */
    ManagementRoutes(AuthService auth, AuthLimiter limiter, AllowedOrigins origins,
                     ApiService.ConnectionSource connections, LongSupplier sessionWord, LongSupplier monotonic) {
        this.auth = auth;
        this.limiter = limiter;
        this.origins = origins;
        this.admins = new AdminService(auth.settings(), sessionWord);
        this.firms = new FirmService(auth.settings());
        this.cap = new Audit.RefusedCap(monotonic);
        this.adminLane = lane("admin", connections);
        this.firmLane = lane("firm", connections);
    }

    private static ApiExecutor<ManagementLane> lane(String name, ApiService.ConnectionSource connections) {
        return new ApiExecutor<>(name, THREADS, MAX_PENDING, () -> new ManagementLane(connections), ManagementLane::close,
                CLOSE_TIMEOUT_MS);
    }

    @Override
    public void onSessionsChanged(Runnable hook) {
        this.sessionsChanged = hook;
    }

    /** {@code hook} runs after a commit that changed what the risk stage reads (accounts, limits, ledger entries). */
    public void onRiskChanged(Runnable hook) {
        this.riskChanged = hook;
    }

    /** The running venue's risk stage, for the actions that need it (P24-7a-2). Before the first request. */
    public void riskDesk(RiskDesk desk, DemoReset demoStart) {
        admins.riskDesk(desk, demoStart);
    }

    @Override
    public Counts counts() {
        return new Counts(refused.get(), refusedNotAudited.get(), rateLimited.get(), busy.get());
    }

    @Override
    public boolean owns(String path) {
        return under(path, ADMIN_PATH) || under(path, FIRM_PATH);
    }

    private static boolean under(String path, String prefix) {
        return path.startsWith(prefix) && (path.length() == prefix.length() || path.charAt(prefix.length()) == '/');
    }

    private long now() {
        return auth.now();
    }

    private static long before(Input in) {
        return in.params.longValue("before", NO_ID, 1L, Long.MAX_VALUE);
    }

    private static LimitRules.Limits limits(Body b) {
        Body l = b.optionalObject("limits", LIMIT_FIELDS);
        return l == null ? null : l.limits();
    }

    private ObjectNode statement(Connection c, long participantId, Input in) throws SQLException {
        return ReportStore.statement(c, mapper, participantId, in.params.date("date"), in.params.afterSeq(),
                in.params.limit());
    }

    // ------------------------------------------------------------------ the event loop side

    /** The ids in {@code path} when it is {@code route}'s, else null. */
    private static List<String> match(Route route, String[] path) {
        String[] segments = route.segments();
        if (segments.length != path.length) return null;
        String id = null;
        for (int i = 0; i < path.length; i++) {
            String want = segments[i];
            if (want.equals("#")) {
                if (!isId(path[i])) return null;
                id = path[i];
            } else if (want.equals("$")) {
                if (!Tokens.isKeyId(path[i])) return null;
                id = path[i];
            } else if (!want.equals(path[i])) {
                return null;
            }
        }
        return id == null ? List.of() : List.of(id);
    }

    /** A positive id in plain digits, with no leading zero. */
    private static boolean isId(String s) {
        if (s.isEmpty() || s.length() > 18 || s.charAt(0) == '0') return false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        }
        return true;
    }

    @Override
    public AuthResponse handle(AuthRequest req, Map<String, List<String>> parameters, Consumer<AuthResponse> done) {
        Guard guard = under(req.path(), ADMIN_PATH) ? Guard.ADMIN : Guard.FIRM;
        String rest = req.path().substring((guard == Guard.ADMIN ? ADMIN_PATH : FIRM_PATH).length());
        String[] path = rest.isEmpty() ? new String[0] : rest.substring(1).split("/", -1);
        Route route = null;
        List<String> ids = null;
        String allow = null;
        for (Route r : ROUTES) {
            if (r.guard != guard) continue;
            List<String> found = match(r, path);
            if (found == null) continue;
            allow = allow == null ? r.method : allow + ", " + r.method;
            if (r.method.equals(req.method())) {
                route = r;
                ids = found;
            }
        }
        if (allow == null) return AuthResponse.NOT_FOUND;
        if (route == null) return AuthResponse.methodNotAllowed(allow);
        if (req.body() == null) return AuthResponse.TOO_LARGE;
        boolean post = route.action != null;
        if (post && (!origins.allows(req.origin()) || !AuthRoutes.isJson(req.contentType()))) return AuthResponse.FORBIDDEN;
        int wait = limiter.admitManagementAddress(req.clientKey());
        if (wait > 0) return limited(wait);
        String token = AuthRoutes.cookie(req.cookies(),
                guard == Guard.ADMIN ? AuthRoutes.ADMIN_COOKIE : AuthRoutes.SESSION_COOKIE);
        if (token == null) return UNAUTHENTICATED;

        Route chosen = route;
        List<String> found = ids;
        boolean queued = (guard == Guard.ADMIN ? adminLane : firmLane).submit(lane -> {
            AuthResponse answer;
            try {
                answer = serve(lane, chosen, found, token, req, parameters);
            } catch (RuntimeException e) {
                lane.rollback(e);
                StackTraceElement[] at = e.getStackTrace();
                log.error("{} {} failed: {} at {}", chosen.method, chosen.full(), e.getClass().getName(),
                        at.length == 0 ? "an unknown place" : at[0]);   // its message could quote the request
                answer = AuthResponse.INTERNAL;
            }
            done.accept(answer);   // every request accepted here gets exactly one answer
        });
        if (queued) return null;
        busy.incrementAndGet();
        return AuthResponse.BUSY;
    }

    private AuthResponse limited(int wait) {
        rateLimited.incrementAndGet();
        return AuthResponse.rateLimited(wait);
    }

    // ------------------------------------------------------------------ the lane side

    private AuthResponse serve(ManagementLane lane, Route route, List<String> ids, String token, AuthRequest req,
                               Map<String, List<String>> parameters) {
        Actor actor;
        Connection c;
        try {
            c = lane.ready();
            actor = actor(c, route.guard, token, req.clientKey());
        } catch (SQLException e) {
            return failed(lane, route, e);
        }
        if (actor == null) return UNAUTHENTICATED;
        long participantId = actor.participantId();
        Tx tx = null;
        boolean ended = false;
        try {
            if (route.guard == Guard.FIRM && !actor.firmAdmin()) throw Refused.forbidden();
            if (route.action != null) {
                int wait = limiter.admitManagementLogin(actor.login());
                if (wait > 0) return limited(wait);
            }
            Input in = new Input(ids, new ApiParams(parameters, route.params), parse(req.body()));
            Result result;
            if (route.read != null) {
                try (Statement s = c.createStatement()) {
                    s.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");   // this transaction only
                }
                result = ok(route.read.run(this, c, actor, in));
            } else {
                tx = new Tx(c, actor, now());
                result = route.action.run(this, tx, in);
            }
            boolean committed = commit(lane, c, route);
            ended = true;
            if (tx == null) return answer(result);
            try {
                if (!committed) {
                    tx.outcome().unknown();
                    return OUTCOME_UNKNOWN;
                }
                log.info("{}: {} by {}", tx.action(route.name),
                        ids.isEmpty() ? "done" : route.targetType + " " + ids.get(0), actor);
                tx.outcome().committed(result.body);
                return answer(result);
            } finally {
                notifyChanged(route);   // also when it only may have happened: asking again costs nothing
            }
        } catch (RiskDesk.Unavailable e) {
            if (!ended) lane.rollback(e);
            busy.incrementAndGet();
            return AuthResponse.error(503, e.getMessage());
        } catch (Refused e) {
            lane.rollback(e);
            return refused(lane, tx == null ? route.name : tx.action(route.name), route, ids, actor,
                    tx == null ? participantId : tx.participantIdAfterRollback(), e);
        } catch (ApiException e) {   // a bad parameter, or what a statement answers for an unknown or purged one
            lane.rollback(e);
            ApiResponse r = e.response();
            return new AuthResponse(r.status(), r.body(), r.retryAfterSeconds(), List.of(), null);
        } catch (SQLException e) {
            Refused raced = Refused.of(Database.constraint(e));
            if (raced == null) return failed(lane, route, e);
            lane.rollback(e);
            return refused(lane, tx == null ? route.name : tx.action(route.name), route, ids, actor,
                    tx == null ? participantId : tx.participantIdAfterRollback(), raced);
        } finally {
            if (tx != null && !ended) tx.outcome().rolledBack();
        }
    }

    private AuthResponse answer(Result result) {
        return new AuthResponse(result.status, bytes(result.body), 0, List.of(), null);
    }

    /**
     * The only way to a route: who the cookie's session belongs to, or null for no live session. A demo session is a
     * trader's that is not a firm admin's. The lookup commits by itself, since it refreshes the session's idle time.
     */
    private Actor actor(Connection c, Guard guard, String token, String clientKey) throws SQLException {
        if (guard == Guard.ADMIN) {
            AuthService.AdminSession s = auth.adminSession(c, token);
            return s == null ? null : Actor.admin(s.adminId(), clientKey);
        }
        AuthService.TraderSession s = auth.session(c, token);
        if (s == null) return null;
        boolean firmAdmin = AuthService.KIND_TRADER.equals(s.kind()) && !s.demo() && "FIRM".equals(s.participantKind())
                && "FIRM_ADMIN".equals(s.role());
        return Actor.trader(s.traderId(), s.participantId(), firmAdmin, s.demo(), clientKey);
    }

    /** The body as JSON; an empty one is an empty object. */
    private JsonNode parse(byte[] body) {
        if (body.length == 0) return mapper.createObjectNode();
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            throw Refused.badRequest(null);
        }
    }

    private byte[] bytes(ObjectNode body) {
        try {
            return mapper.writeValueAsBytes(body);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot serialize a management answer", e);
        }
    }

    /**
     * @return false when nobody can say whether it committed
     * @throws SQLException when the server answered that it did not: a deferred rule or a deadlock
     */
    private static boolean commit(ManagementLane lane, Connection c, Route route) throws SQLException {
        try {
            c.commit();
            return true;
        } catch (SQLException e) {
            String state = e.getSQLState();
            if (route.read != null || state != null && (state.startsWith("23") || state.startsWith("40"))) throw e;
            log.error("The outcome of {} is unknown: its commit was not answered ({})", route.name, Database.describe(e));
            lane.close();
            return false;
        }
    }

    private void notifyChanged(Route route) {
        Runnable sessions = sessionsChanged;
        Runnable risk = riskChanged;
        if (sessions != null && (route.effect == Effect.SESSIONS || route.effect == Effect.BOTH)) sessions.run();
        if (risk != null && (route.effect == Effect.RISK || route.effect == Effect.BOTH)) risk.run();
    }

    private AuthResponse refused(ManagementLane lane, String action, Route route, List<String> ids, Actor actor, long participantId,
                                 Refused e) {
        if (e.rule()) {
            refused.incrementAndGet();
            // Anyone may be the demo's trader, so its attempts are counted and never written.
            if (actor.demo() || !cap.admit(actor)) {
                refusedNotAudited.incrementAndGet();
            } else {
                record(lane, action, route, ids, actor, participantId, e);
            }
        }
        String field = e.field() == null ? "" : ",\"field\":\"" + e.field() + "\"";   // always one of our own names
        String values = e.values().isEmpty() ? "" : ",\"values\":[\"" + String.join("\",\"", e.values()) + "\"]";
        return new AuthResponse(e.status(), ("{\"error\":\"" + e.code() + "\"" + field + values + "}").getBytes(StandardCharsets.UTF_8),
                0, List.of(), null);
    }

    private void record(ManagementLane lane, String action, Route route, List<String> ids, Actor actor, long participantId, Refused e) {
        try {
            Connection c = lane.ready();
            Audit.refused(c, actor, now(), action, ids.isEmpty() ? null : route.targetType,
                    ids.isEmpty() ? null : ids.get(0), participantId, e.code());
            c.commit();
        } catch (SQLException failure) {
            lane.rollback(failure);
            refusedNotAudited.incrementAndGet();
            log.warn("A refused {} by {} could not be recorded ({})", action, actor, Database.describe(failure));
        }
    }

    private static AuthResponse failed(ManagementLane lane, Route route, SQLException e) {
        lane.rollback(e);
        String state = e.getSQLState();
        if (Database.isLockTimeout(e) || "57014".equals(state) || state != null && state.startsWith("40")) {
            log.warn("{} gave up waiting for the database ({})", route.name, Database.describe(e));
            return AuthResponse.BUSY;
        }
        if (Database.isUnavailable(e) || state != null && state.startsWith("57P")) {
            lane.close();
            log.warn("{} answers 503: the database cannot be reached ({})", route.name, Database.describe(e));
            return AuthResponse.DATABASE_UNAVAILABLE;
        }
        log.error("{} failed ({})", route.name, Database.describe(e));
        return AuthResponse.INTERNAL;
    }

    /** Requests queued or running now, on both lanes; for tests. */
    int pending() {
        return adminLane.pending() + firmLane.pending();
    }

    @Override
    public void close() {
        adminLane.close();
        firmLane.close();
    }
}
