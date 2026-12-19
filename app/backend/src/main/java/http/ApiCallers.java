package http;

import auth.AuthService;
import auth.Tokens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.function.Consumer;

/**
 * Who an {@code /api} request acts for (P24-4, D9), found from the same credentials as a WebSocket upgrade
 * ({@link UpgradeAuth}) but on a lane of its own: one thread, one connection, {@value #MAX_PENDING} pending. Reports
 * asked for in a burst can then not hold up a participant's reconnect.
 *
 * <p>The lane's connection is read-write, unlike the report connections: finding a session refreshes its idle time
 * ({@code auth_session.last_seen_ts}), as a WebSocket upgrade and the recheck of open channels do, so a signed-in
 * user who only reads statements is not signed out for being idle. A key's use is noted at most once a minute.
 *
 * <p>While sign-in is not enforced every request is the house's: credentials are not read, there is no lane and
 * nothing reaches the database. Once enforced:
 * <ul>
 *   <li>an {@code Origin} that is not on the list is refused with 403. None is needed: a browser sends none on a
 *       same-origin GET, and the cookie is {@code SameSite=Strict};</li>
 *   <li>an API key decides alone: not valid 401, without the read scope 403;</li>
 *   <li>a session cookie names its trader's participant; expired or unknown, the request is signed out;</li>
 *   <li>nothing: signed out. What that may read is the route's business.</li>
 * </ul>
 * A full lane or an unreachable database answers 503 with {@code Retry-After}.
 */
public final class ApiCallers implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ApiCallers.class);

    static final int MAX_PENDING = 32;
    private static final long CLOSE_TIMEOUT_MS = 5_000L;

    /**
     * One of the two: the participant the request acts for ({@link ApiRequest#SIGNED_OUT} for nobody), or the
     * answer that refuses it.
     */
    public record Decision(long participantId, ApiResponse refusal) {
        static final Decision HOUSE = caller(ApiRequest.HOUSE);
        static final Decision SIGNED_OUT = caller(ApiRequest.SIGNED_OUT);

        static Decision caller(long participantId) {
            return new Decision(participantId, null);
        }

        static Decision refuse(ApiResponse refusal) {
            return new Decision(ApiRequest.SIGNED_OUT, refusal);
        }
    }

    private final AuthService service;
    private final AllowedOrigins origins;
    /** Null while sign-in is not enforced. */
    private final ApiExecutor<AuthConnection> lane;

    ApiCallers(AuthService service, ApiService.ConnectionSource connections) {
        this.service = service;
        this.origins = new AllowedOrigins(service.settings().allowedOrigins());
        this.lane = !service.settings().enforced() ? null : new ApiExecutor<>("api-auth", 1, MAX_PENDING,
                () -> new AuthConnection(connections, AuthRoutes.STATEMENT_TIMEOUT_MS), AuthConnection::close,
                CLOSE_TIMEOUT_MS);
    }

    /** Whether a request can reach the database to find its caller; for tests. */
    boolean hasLane() {
        return lane != null;
    }

    /**
     * Called on the event loop; never blocks and never touches the database.
     *
     * @param done receives the decision later, on the lane's thread, when this returns null
     */
    public Decision resolve(UpgradeHandler.Request req, Consumer<Decision> done) {
        if (lane == null) return Decision.HOUSE;
        if (req.origin() != null && !origins.allows(req.origin())) return Decision.refuse(ApiResponse.FORBIDDEN);

        String key = UpgradeAuth.bearer(req.authorization());
        if (key != null) {
            if (Tokens.splitApiKey(key) == null) return Decision.refuse(ApiResponse.UNAUTHENTICATED);
            return submit(c -> {
                AuthService.ApiPrincipal p = service.authenticateApiKey(c, key);
                if (p == null) return Decision.refuse(ApiResponse.UNAUTHENTICATED);
                return p.read() ? Decision.caller(p.participantId()) : Decision.refuse(ApiResponse.FORBIDDEN);
            }, done);
        }
        String token = AuthRoutes.cookie(req.cookies(), AuthRoutes.SESSION_COOKIE);
        if (token == null || !Tokens.isToken(token)) return Decision.SIGNED_OUT;
        return submit(c -> {
            AuthService.TraderSession s = service.session(c, token);
            return s == null ? Decision.SIGNED_OUT : Decision.caller(s.participantId());
        }, done);
    }

    private Decision submit(AuthConnection.Work<Decision> work, Consumer<Decision> done) {
        boolean queued = lane.submit(connection -> {
            Decision decision;
            try {
                decision = connection.run(work);
            } catch (SQLException | RuntimeException e) {
                log.warn("The caller of an /api request could not be found: {}", e.toString());
                decision = Decision.refuse(ApiResponse.DATABASE_UNAVAILABLE);
            }
            done.accept(decision);
        });
        return queued ? null : Decision.refuse(ApiResponse.BUSY);
    }

    @Override
    public void close() {
        if (lane != null) lane.close();
    }
}
