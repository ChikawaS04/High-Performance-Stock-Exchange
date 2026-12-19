package http;

import util.AuthStatus;

import java.util.function.Consumer;

/**
 * What the HTTP router calls for {@code /auth} (P24-2). Like {@link ApiHandler}: the router owns the Netty side,
 * this side sees plain requests and answers with bytes.
 */
public interface AuthHandler extends AutoCloseable {

    /**
     * Starts a request under {@code /auth}. Called on the event loop; never blocks and never touches the database.
     *
     * @param done receives the answer later, on an executor thread, when this returns null
     * @return the answer now (a 404, 405, 413, 403, 429, 400 or a full executor), or null if {@code done} will get it
     */
    AuthResponse handle(AuthRequest request, Consumer<AuthResponse> done);

    /** The counts {@code /health} shows. */
    AuthStatus status();

    /** Who a WebSocket upgrade acts for (P24-3); null when this handler does not decide it, and none is checked. */
    default UpgradeHandler upgrades() {
        return null;
    }

    /** Who an {@code /api} request acts for (P24-4); null when this handler does not decide it: then the house. */
    default ApiCallers callers() {
        return null;
    }

    /** {@code hook} runs, on an executor thread, after a request that may have ended a session has committed. */
    default void onSessionsChanged(Runnable hook) {
    }

    /** Stops the executor, bounded. Requests not yet answered never are. */
    @Override
    void close();
}
