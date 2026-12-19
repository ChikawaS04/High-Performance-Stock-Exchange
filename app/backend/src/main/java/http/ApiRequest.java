package http;

import java.util.List;
import java.util.Map;

/**
 * One {@code /api} GET request, copied off the Netty event loop's request object before it is released:
 * the path without its query string, and the decoded query parameters in the order they arrived.
 * Holds no Netty type, so this package never imports {@code io.netty}.
 *
 * @param participantId whose data it may read (P24-4, D9): {@link #SIGNED_OUT} for public data only. Never taken
 *                      from the parameters
 */
public record ApiRequest(String path, Map<String, List<String>> parameters, long participantId) {

    /** Every request while sign-in is not enforced. */
    public static final long HOUSE = 1L;
    /** A request that names nobody, and every request to a route that does not ask who is calling. */
    public static final long SIGNED_OUT = -1L;

    public ApiRequest {
        parameters = Map.copyOf(parameters);
    }

    boolean signedOut() {
        return participantId <= 0;
    }
}
