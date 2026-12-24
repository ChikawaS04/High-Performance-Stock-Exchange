package http;

import auth.AuthCounters;
import auth.AuthService;
import auth.Tokens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Authentication of the WebSocket upgrade (P24-3, D7), on its own lane: one thread and one connection, apart from
 * the {@code /auth} executor, so a burst of password hashing cannot hold up a participant's reconnect.
 *
 * <p>While sign-in is not enforced there is no lane at all. Every channel is the house, whatever it presents, and
 * a foreign {@code Origin} is only counted: credentials are not read, so no order can enter the journal for
 * another participant before routing, ownership and risk checks exist.
 *
 * <p>Once enforced, in this order:
 * <ul>
 *   <li>an {@code Origin} that is not on the list is refused with 403, whatever else is presented or not: browsers
 *       always send one, so this is a foreign page;</li>
 *   <li>{@code Authorization: Bearer} is an API key (a browser cannot set it on a WebSocket). Valid: the key's
 *       trader. Anything else: 401. It decides even when a cookie is there too. Another scheme, such as the Basic
 *       header a browser adds on a site behind a password, is not a key and is ignored;</li>
 *   <li>a session cookie needs an {@code Origin}: without one it is refused with 403. Valid: the session's trader.
 *       Expired or unknown: a signed-out channel, because the terminal cannot read a 401 and would reconnect
 *       for ever;</li>
 *   <li>nothing: a signed-out channel, market data only.</li>
 * </ul>
 * A full lane or an unreachable database answers 503 with {@code Retry-After}.
 */
final class UpgradeAuth implements UpgradeHandler {

    private static final Logger log = LoggerFactory.getLogger(UpgradeAuth.class);

    static final int MAX_PENDING = 32;
    private static final long CLOSE_TIMEOUT_MS = 5_000L;
    private static final String BEARER = "bearer";

    private static final AuthResponse INVALID_KEY = AuthResponse.error(401, "UNAUTHENTICATED");

    private final AuthService service;
    private final AuthCounters counters;
    private final AllowedOrigins origins;
    /** Null while sign-in is not enforced: nothing here can then reach the database. */
    private final ApiExecutor<AuthConnection> lane;

    UpgradeAuth(AuthService service, ApiService.ConnectionSource connections) {
        this(service, connections, MAX_PENDING);
    }

    UpgradeAuth(AuthService service, ApiService.ConnectionSource connections, int maxPending) {
        this.service = service;
        this.counters = service.counters();
        this.origins = new AllowedOrigins(service.settings().allowedOrigins());
        this.lane = !service.settings().enforced() ? null : new ApiExecutor<>("ws-auth", 1, maxPending,
                () -> new AuthConnection(connections, AuthRoutes.STATEMENT_TIMEOUT_MS), AuthConnection::close,
                CLOSE_TIMEOUT_MS);
    }

    /** Tasks queued or running now; for tests. */
    int pending() {
        return lane.pending();
    }

    /** Whether an upgrade can reach the database at all; for tests. */
    boolean hasLane() {
        return lane != null;
    }

    @Override
    public Decision handle(Request req, Consumer<Decision> done) {
        boolean foreign = req.origin() != null && !origins.allows(req.origin());
        if (foreign) counters.noteForeignOrigin();
        if (lane == null) {
            counters.noteUpgradeHouse();
            return Decision.accept(Identity.HOUSE);
        }
        if (foreign) return refuse(AuthResponse.FORBIDDEN);

        String key = bearer(req.authorization());
        if (key != null) {
            if (Tokens.splitApiKey(key) == null) return refuse(INVALID_KEY);
            return submit(c -> {
                AuthService.ApiPrincipal p = service.authenticateApiKey(c, key);
                return p == null ? null : new Identity(p.participantId(), p.traderId(), p.trade(),
                        new Credential(true, p.keyId()), Long.MAX_VALUE);
            }, done);
        }

        String token = AuthRoutes.cookie(req.cookies(), AuthRoutes.SESSION_COOKIE);
        if (token == null) return signedOut();
        if (req.origin() == null) return refuse(AuthResponse.FORBIDDEN);
        if (!Tokens.isToken(token)) return signedOut();
        return submit(c -> {
            AuthService.ChannelSession s = service.channelSession(c, token);
            return s == null ? Identity.PUBLIC : new Identity(s.participantId(), s.traderId(), s.mayTrade(),
                    s.firmAdmin(), new Credential(false, s.sessionId()), s.absoluteExpiresTs());
        }, done);
    }

    /** Runs {@code work} on the lane; a null identity is a bad key. Counted once, after the work is done. */
    private Decision submit(AuthConnection.Work<Identity> work, Consumer<Decision> done) {
        boolean queued = lane.submit(connection -> {
            Decision decision;
            try {
                decision = decide(connection.run(work));
            } catch (SQLException | RuntimeException e) {
                log.warn("A WebSocket upgrade could not be authenticated: {}", e.toString());
                counters.noteUpgradeUnavailable();
                decision = Decision.refuse(AuthResponse.DATABASE_UNAVAILABLE);
            }
            done.accept(decision);
        });
        if (queued) return null;
        counters.noteUpgradeUnavailable();
        return Decision.refuse(AuthResponse.BUSY);
    }

    private Decision decide(Identity identity) {
        if (identity == null) return refuse(INVALID_KEY);
        if (identity.signedOut()) return signedOut();
        if (identity.credential().apiKey()) counters.noteUpgradeKey();
        else counters.noteUpgradeSession();
        return Decision.accept(identity);
    }

    private Decision refuse(AuthResponse answer) {
        counters.noteUpgradeRefused();
        return Decision.refuse(answer);
    }

    private Decision signedOut() {
        counters.noteUpgradePublic();
        return Decision.accept(Identity.PUBLIC);
    }

    /** The credentials of a {@code Bearer} header, empty when it has none; null for no header or another scheme. */
    static String bearer(String authorization) {
        if (authorization == null) return null;
        String text = authorization.trim();
        int space = text.indexOf(' ');
        String scheme = space < 0 ? text : text.substring(0, space);
        if (!BEARER.equalsIgnoreCase(scheme)) return null;
        return space < 0 ? "" : text.substring(space + 1).trim();
    }

    @Override
    public boolean recheck(Set<Claim> claims, Consumer<Set<Claim>> done) {
        if (lane == null) return false;
        return lane.submit(connection -> {
            Set<Claim> ended;
            try {
                ended = ended(claims, connection);
            } catch (SQLException | RuntimeException e) {
                ended = null;
                log.warn("Open channels could not be checked against the database; they stay until it answers: {}",
                        e.toString());
            }
            done.accept(ended);
        });
    }

    private Set<Claim> ended(Set<Claim> claims, AuthConnection connection) throws SQLException {
        Set<String> sessions = new HashSet<>();
        Set<String> keys = new HashSet<>();
        for (Claim claim : claims) {
            (claim.credential().apiKey() ? keys : sessions).add(claim.credential().id());
        }
        AuthService.Live live = connection.run(c -> service.refreshLive(c, sessions, keys));
        Set<Claim> ended = new HashSet<>();
        for (Claim claim : claims) {
            String id = claim.credential().id();
            Boolean mayTrade = (claim.credential().apiKey() ? live.keys() : live.sessions()).get(id);
            boolean firmAdmin = !claim.credential().apiKey() && live.firmAdmins().contains(id);
            // A changed right ends the channel too: the client reconnects and is bound to what it may do now.
            if (mayTrade == null || mayTrade != claim.mayTrade() || firmAdmin != claim.firmAdmin()) ended.add(claim);
        }
        return ended;
    }

    @Override
    public void noteAuthenticatedChannels(int open) {
        counters.setAuthenticatedChannels(open);
    }

    @Override
    public void noteChannelClosed() {
        counters.noteChannelClosed();
    }

    @Override
    public void close() {
        if (lane != null) lane.close();
    }
}
