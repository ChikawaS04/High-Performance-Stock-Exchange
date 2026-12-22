package http;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * What the HTTP router calls for {@code /api/admin} and {@code /api/firm} (P24-7a). Like {@link AuthHandler}: the
 * router owns the Netty side, this side sees plain requests and answers with bytes.
 */
public interface ManagementHandler extends AutoCloseable {

    /** Counts for {@code /health}, since the start: no login, address or route. */
    record Counts(long refused, long refusedNotAudited, long rateLimited, long busy) {
    }

    /** Whether {@code path} is one this handler answers, a 404 included. */
    boolean owns(String path);

    /**
     * Starts a request. Called on the event loop; never blocks and never touches the database.
     *
     * @param parameters the decoded query parameters
     * @param done       receives the answer later, on a lane's thread, when this returns null
     * @return the answer now, or null if {@code done} will get it
     */
    AuthResponse handle(AuthRequest request, Map<String, List<String>> parameters, Consumer<AuthResponse> done);

    Counts counts();

    /** {@code hook} runs, on a lane's thread, after an action that may have ended a channel's right has committed. */
    void onSessionsChanged(Runnable hook);

    /** Stops the lanes, bounded. Requests not yet answered never are. */
    @Override
    void close();
}
